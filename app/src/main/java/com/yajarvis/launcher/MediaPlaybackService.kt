package com.yajarvis.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground media service showing YaJarvis speaker playback controls and album art
 * in the Android notification shade and lock screen via native MediaStyle + MediaSession.
 */
class MediaPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSession? = null
    private var pollJob: Job? = null
    private var volumeDebounceJob: Job? = null
    private var immediateRefreshJob: Job? = null
    private var likeJob: Job? = null
    private val volumeSeq = AtomicLong(0L)

    private var speakerId: String = ""
    private var baseUrl: String = ""
    private var speakerName: String = "YaJarvis"

    private var lastSnapshot: MusicSnapshot? = null
    private var lastWidgetKey: String = ""
    private var cachedArtUrl: String = ""
    private var cachedArtBitmap: Bitmap? = null
    private var remoteVolumeAttached: Boolean = false

    private var outputsUnsupportedUntilMs: Long = 0L
    private var canShowOutputPicker: Boolean = false
    private var outputActiveLabel: String = ""
    private var outputHasNonLocalRouting: Boolean = false

    @Volatile
    private var fineSteps: Boolean = false

    @Volatile
    private var lastLocalVolAtMs: Long = 0L

    private var volumeProvider: VolumeProvider = createVolumeProvider(
        maxSteps = RemoteVolumeController.maxStepsFor(false),
        initialStep = 5,
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureChannel()
        val session = MediaSession(this, "YaJarvisMediaPlayer").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = runMusicAction("resume")
                override fun onPause() = runMusicAction("pause")
                override fun onSkipToNext() = runMusicAction("next")
                override fun onSkipToPrevious() = runMusicAction("prev")
                override fun onStop() = stopSpeakerPlayback()
                override fun onSeekTo(pos: Long) {
                    if (pos >= 0L) runMusicAction("seek", pos / 1000.0)
                }
                override fun onCustomAction(action: String, extras: Bundle?) {
                    if (action == CUSTOM_ACTION_LIKE) {
                        toggleTrackLike()
                    }
                }
            })
            setPlaybackToLocal(LOCAL_MEDIA_ATTRS)
        }
        mediaSession = session
        syncRemoteVolumeAttachment(refreshAfterReattach = false)
        session.isActive = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SYNC -> {
                val nextId = intent.getStringExtra(EXTRA_SPEAKER_ID).orEmpty()
                val nextUrl = intent.getStringExtra(EXTRA_BASE_URL).orEmpty()
                val nextName = intent.getStringExtra(EXTRA_SPEAKER_NAME).orEmpty().ifBlank { "YaJarvis" }
                if (nextUrl.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val pinnedHost = bridgePriorityHost(this)
                if (pinnedHost.isNotBlank() && !matchesHost(nextUrl, pinnedHost)) {
                    return START_NOT_STICKY
                }
                val speakerChanged = nextId != speakerId || nextUrl != baseUrl
                speakerId = nextId
                baseUrl = nextUrl
                speakerName = nextName
                if (speakerChanged) {
                    cachedArtUrl = ""
                    cachedArtBitmap = null
                    lastSnapshot = null
                    outputsUnsupportedUntilMs = 0L
                    canShowOutputPicker = false
                    outputActiveLabel = ""
                    outputHasNonLocalRouting = false
                }
                syncRemoteVolumeAttachment(refreshAfterReattach = false)
                mediaSession?.setSessionActivity(buildOpenSpeakerPendingIntent())
                startForegroundCompat(buildNotification(lastSnapshot))
                if (pollJob?.isActive != true || speakerChanged) {
                    startPolling()
                }
            }
            ACTION_PREV -> runMusicAction("prev")
            ACTION_TOGGLE -> {
                val playing = lastSnapshot?.let { it.playing && !it.paused } ?: false
                runMusicAction(if (playing) "pause" else "resume")
            }
            ACTION_NEXT -> runMusicAction("next")
            ACTION_LIKE -> toggleTrackLike()
            ACTION_STOP -> stopSpeakerPlayback()
            ACTION_DISMISS -> {
                stopForegroundCompat()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun createVolumeProvider(maxSteps: Int, initialStep: Int): VolumeProvider {
        val clamped = initialStep.coerceIn(0, maxSteps)
        return object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, maxSteps, clamped) {
            override fun onAdjustVolume(direction: Int) {
                when {
                    direction > 0 -> applyVolumeStep(currentVolume + 1, 1)
                    direction < 0 -> applyVolumeStep(currentVolume - 1, -1)
                }
            }

            override fun onSetVolumeTo(volume: Int) {
                applyVolumeStep(volume, 0)
            }
        }
    }

    private fun applyVolumeStep(rawStep: Int, direction: Int) {
        if (baseUrl.isBlank()) return
        val usedFine = fineSteps
        val prevPct = RemoteVolumeController.stepToPercent(volumeProvider.currentVolume, usedFine)
        val step = rawStep.coerceIn(0, RemoteVolumeController.maxStepsFor(usedFine))
        val targetPct = RemoteVolumeController.stepToPercent(step, usedFine)
        volumeProvider.currentVolume = step
        lastLocalVolAtMs = SystemClock.elapsedRealtime()
        val seq = volumeSeq.incrementAndGet()
        volumeDebounceJob?.cancel()
        volumeDebounceJob = scope.launch(Dispatchers.IO) {
            delay(120L)
            val store = SecretStore(this@MediaPlaybackService)
            val syncAll = store.syncAllVolumeEnabled
            val allSpeakers = if (syncAll) store.loadSavedSpeakers() else emptyList()
            val result = SpeakerApi.setVolumeWithOptionalSync(baseUrl, targetPct, syncAll, allSpeakers, button = true)
            if (result is VolumeSetResult.Ok) {
                var finalPct = result.volume.percent
                val roundedOdd = usedFine && targetPct % 10 != 0 && finalPct % 10 == 0 && finalPct != targetPct
                if (roundedOdd && direction < 0 && finalPct == prevPct && prevPct >= 10) {
                    val fb = SpeakerApi.setVolumeWithOptionalSync(baseUrl, (prevPct - 10).coerceAtLeast(0), syncAll, allSpeakers, button = true)
                    if (fb is VolumeSetResult.Ok) finalPct = fb.volume.percent
                }
                withContext(Dispatchers.Main) {
                    if (seq == volumeSeq.get()) {
                        lastLocalVolAtMs = SystemClock.elapsedRealtime()
                        updateVolumeScale(finalPct, if (roundedOdd) false else null)
                    }
                }
            }
        }
    }

    private fun syncRemoteVolumeAttachment(refreshAfterReattach: Boolean) {
        val apply = {
            val session = mediaSession
            if (session != null) {
                val hasUi = hasActiveSpeakerUi()
                val hwEnabled = SecretStore(this).hardwareVolumeEnabled
                val streamActive = AudioBridgeService.state.value.mediaStreamActive
                val wantRemote = shouldAttachServiceRemoteVolume(
                    hasActiveUi = hasUi,
                    playing = lastSnapshot?.playing,
                    paused = lastSnapshot?.paused,
                    hardwareVolumeEnabled = hwEnabled,
                ) || (streamActive && !hasUi && hwEnabled)
                if (wantRemote && !remoteVolumeAttached) {
                    session.setPlaybackToRemote(volumeProvider)
                    remoteVolumeAttached = true
                    val url = baseUrl
                    if (refreshAfterReattach && url.isNotBlank()) {
                        scope.launch(Dispatchers.IO) {
                            val vol = SpeakerApi.fetchSpeakerVolume(url) ?: return@launch
                            withContext(Dispatchers.Main) {
                                if (url == baseUrl && remoteVolumeAttached &&
                                    (lastLocalVolAtMs == 0L || SystemClock.elapsedRealtime() - lastLocalVolAtMs >= 1500L)
                                ) {
                                    updateVolumeScale(vol.percent, vol.fineSteps)
                                }
                            }
                        }
                    }
                } else if (!wantRemote && remoteVolumeAttached) {
                    session.setPlaybackToLocal(LOCAL_MEDIA_ATTRS)
                    remoteVolumeAttached = false
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply()
        } else {
            mainHandler.post(apply)
        }
    }

    private fun triggerImmediateRefresh() {
        val trigger = {
            if (baseUrl.isNotBlank()) {
                immediateRefreshJob?.cancel()
                immediateRefreshJob = scope.launch(Dispatchers.IO) {
                    refreshOnce()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            trigger()
        } else {
            mainHandler.post(trigger)
        }
    }

    private fun buildOpenSpeakerPendingIntent(): PendingIntent {
        val openIntent = Intent(this, SpeakerWebActivity::class.java).apply {
            putExtra(SpeakerWebActivity.EXTRA_ID, speakerId)
            putExtra(SpeakerWebActivity.EXTRA_URL, baseUrl)
            putExtra(SpeakerWebActivity.EXTRA_TITLE, speakerName)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun updateVolumeScale(percent: Int, newFine: Boolean?) {
        val clamped = percent.coerceIn(0, 100)
        if (newFine != null && newFine != fineSteps) {
            fineSteps = newFine
            val next = createVolumeProvider(
                RemoteVolumeController.maxStepsFor(fineSteps),
                RemoteVolumeController.percentToStep(clamped, fineSteps),
            )
            volumeProvider = next
            if (remoteVolumeAttached) {
                mediaSession?.setPlaybackToRemote(next)
            }
        } else {
            volumeProvider.currentVolume = RemoteVolumeController.percentToStep(clamped, fineSteps)
        }
    }

    private fun runMusicAction(action: String, sec: Double? = null) {
        if (baseUrl.isBlank()) return
        scope.launch(Dispatchers.IO) {
            SpeakerApi.sendMusicAction(baseUrl, action, sec)
            delay(250L)
            refreshOnce()
            YaJarvisWidgetProvider.requestRefreshAll(this@MediaPlaybackService)
        }
    }

    private fun toggleTrackLike() {
        val url = baseUrl
        if (url.isBlank()) return
        if (likeJob?.isActive == true) return
        likeJob = scope.launch(Dispatchers.IO) {
            val snap = lastSnapshot?.takeIf { it.canLike }
                ?: SpeakerApi.fetchMusicSnapshot(url)?.takeIf { it.canLike }
                ?: return@launch
            val nextLiked = !snap.liked
            val res = SpeakerApi.setTrackLike(url, snap, nextLiked)
            if (res is ApiActionResult.Ok) {
                withContext(Dispatchers.Main) {
                    if (url == baseUrl) {
                        val updated = (lastSnapshot ?: snap).copy(liked = nextLiked)
                        lastSnapshot = updated
                        updateMediaSession(updated, cachedArtBitmap)
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIFICATION_ID, buildNotification(updated))
                    }
                }
                delay(250L)
                refreshOnce()
                YaJarvisWidgetProvider.requestRefreshAll(this@MediaPlaybackService)
            }
        }
    }

    private fun stopSpeakerPlayback() {
        val url = baseUrl
        if (url.isBlank()) {
            stopSelf()
            return
        }
        scope.launch(Dispatchers.IO) {
            SpeakerApi.sendMusicAction(url, "stop")
            YaJarvisWidgetProvider.requestRefreshAll(this@MediaPlaybackService)
            withContext(Dispatchers.Main) {
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            var idleTicks = 0
            var failTicks = 0
            while (isActive) {
                if (!SecretStore(this@MediaPlaybackService).mediaNotificationEnabled) {
                    withContext(Dispatchers.Main) {
                        stopForegroundCompat()
                        stopSelf()
                    }
                    return@launch
                }
                val active = refreshOnce()
                when (active) {
                    null -> {
                        failTicks++
                        if (failTicks >= MAX_FAIL_TICKS) {
                            withContext(Dispatchers.Main) {
                                stopForegroundCompat()
                                stopSelf()
                            }
                            return@launch
                        }
                    }
                    false -> {
                        failTicks = 0
                        idleTicks++
                        if (idleTicks >= MAX_IDLE_TICKS) {
                            withContext(Dispatchers.Main) {
                                stopForegroundCompat()
                                stopSelf()
                            }
                            return@launch
                        }
                    }
                    true -> {
                        failTicks = 0
                        idleTicks = 0
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun refreshOnce(): Boolean? {
        val url = baseUrl
        if (url.isBlank()) return false
        val snap = SpeakerApi.fetchMusicSnapshot(url) ?: return null
        val vol = SpeakerApi.fetchSpeakerVolume(url)
        val nowMs = SystemClock.elapsedRealtime()
        var nextUnsupportedUntil = outputsUnsupportedUntilMs
        var nextCanShowOutputs = canShowOutputPicker
        var nextOutputLabel = outputActiveLabel
        var nextOutputNonLocal = outputHasNonLocalRouting
        if (nowMs >= nextUnsupportedUntil) {
            when (val outRes = SpeakerApi.fetchOutputsSnapshot(url)) {
                is OutputsFetchResult.Supported -> {
                    nextUnsupportedUntil = 0L
                    nextCanShowOutputs = outRes.snapshot.canShowPicker
                    nextOutputLabel = outRes.snapshot.displayRouteLabel
                    nextOutputNonLocal = outRes.snapshot.hasNonLocalRouting
                }
                OutputsFetchResult.Unsupported -> {
                    nextUnsupportedUntil = nowMs + OUTPUTS_UNSUPPORTED_TTL_MS
                    nextCanShowOutputs = false
                    nextOutputLabel = ""
                    nextOutputNonLocal = false
                }
                OutputsFetchResult.Unauthorized, is OutputsFetchResult.Error -> Unit
            }
        }
        var art = cachedArtBitmap
        val artCacheKey = if (snap.artUrl.isNotBlank() || snap.fallbackArtUrl.isNotBlank()) {
            "${snap.artUrl}|${snap.fallbackArtUrl}"
        } else ""
        if (artCacheKey.isNotBlank() && artCacheKey != cachedArtUrl) {
            art = CoverArtLoader.loadBitmap(
                artUrl = snap.artUrl,
                speakerBaseUrl = url,
                maxSizePx = 512,
                fallbackArtUrl = snap.fallbackArtUrl,
            )
            cachedArtUrl = artCacheKey
            cachedArtBitmap = art
        } else if (artCacheKey.isBlank()) {
            cachedArtUrl = ""
            cachedArtBitmap = null
            art = null
        }
        withContext(Dispatchers.Main) {
            if (url != baseUrl) return@withContext
            lastSnapshot = snap
            outputsUnsupportedUntilMs = nextUnsupportedUntil
            canShowOutputPicker = nextCanShowOutputs
            outputActiveLabel = nextOutputLabel
            outputHasNonLocalRouting = nextOutputNonLocal
            syncRemoteVolumeAttachment(refreshAfterReattach = false)
            if (vol != null && (lastLocalVolAtMs == 0L || SystemClock.elapsedRealtime() - lastLocalVolAtMs >= 1500L)) {
                updateVolumeScale(vol.percent, vol.fineSteps)
            }
            updateMediaSession(snap, art)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(snap))
            val widgetKey = "${snap.trackId}|${snap.title}|${snap.playing}|${snap.paused}|${snap.canLike}|${snap.liked}|$nextCanShowOutputs|$nextOutputLabel"
            if (widgetKey != lastWidgetKey) {
                lastWidgetKey = widgetKey
                YaJarvisWidgetProvider.requestRefreshAll(this@MediaPlaybackService)
                OutputTileService.requestRefresh(this@MediaPlaybackService)
            }
        }
        return snap.playing || snap.paused
    }

    private fun updateMediaSession(snap: MusicSnapshot, art: Bitmap?) {
        val session = mediaSession ?: return
        val title = snap.title.ifBlank { if (snap.playing) "Играет музыка" else "Пауза" }
        val routeLabel = if (canShowOutputPicker && outputActiveLabel.isNotBlank()) outputActiveLabel else speakerName
        val artist = if (canShowOutputPicker && outputHasNonLocalRouting && outputActiveLabel.isNotBlank()) {
            if (snap.author.isNotBlank()) "${snap.author} · $routeLabel" else routeLabel
        } else {
            snap.author.ifBlank { speakerName }
        }
        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, routeLabel)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, (snap.durationSec * 1000.0).toLong().coerceAtLeast(0L))
        if (art != null) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            meta.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
        }
        session.setMetadata(meta.build())

        val stateCode = when {
            snap.playing && !snap.paused -> PlaybackState.STATE_PLAYING
            snap.paused -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        val speed = if (stateCode == PlaybackState.STATE_PLAYING) 1f else 0f
        var actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP
        if (snap.durationSec > 0.0) {
            actions = actions or PlaybackState.ACTION_SEEK_TO
        }
        val stateBuilder = PlaybackState.Builder()
            .setActions(actions)
            .setState(stateCode, (snap.positionSec * 1000.0).toLong().coerceAtLeast(0L), speed)
        if (snap.canLike) {
            stateBuilder.addCustomAction(
                PlaybackState.CustomAction.Builder(
                    CUSTOM_ACTION_LIKE,
                    if (snap.liked) "Убрать лайк" else "Нравится",
                    if (snap.liked) R.drawable.ic_thumb_up_filled else R.drawable.ic_thumb_up_outline,
                ).build()
            )
        }
        session.setPlaybackState(stateBuilder.build())
    }

    private fun buildNotification(snap: MusicSnapshot?): Notification {
        val playing = snap?.let { it.playing && !it.paused } ?: true
        val title = snap?.title?.takeIf { it.isNotBlank() } ?: speakerName
        val routeLabel = if (canShowOutputPicker && outputActiveLabel.isNotBlank()) outputActiveLabel else speakerName
        val subtitle = when {
            snap == null -> "Подключение…"
            snap.author.isNotBlank() -> "${snap.author} · $routeLabel"
            else -> routeLabel
        }

        val contentPi = buildOpenSpeakerPendingIntent()

        val prevAction = buildAction(R.drawable.ic_skip_prev, "Назад", ACTION_PREV, 101)
        val toggleAction = buildAction(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            if (playing) "Пауза" else "Играть",
            ACTION_TOGGLE,
            102,
        )
        val nextAction = buildAction(R.drawable.ic_skip_next, "Вперёд", ACTION_NEXT, 103)
        val stopAction = buildAction(R.drawable.ic_stop, "Стоп", ACTION_STOP, 104)

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.let { style.setMediaSession(it.sessionToken) }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ring)
            .setColor(getColor(R.color.yj_acc))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentPi)
            .setDeleteIntent(servicePendingIntent(ACTION_DISMISS, 105))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .addAction(prevAction)
            .addAction(toggleAction)
            .addAction(nextAction)
            .addAction(stopAction)
            .setStyle(style)

        if (snap?.canLike == true) {
            builder.addAction(
                buildAction(
                    if (snap.liked) R.drawable.ic_thumb_up_filled else R.drawable.ic_thumb_up_outline,
                    if (snap.liked) "Убрать лайк" else "Нравится",
                    ACTION_LIKE,
                    106,
                )
            )
        }

        cachedArtBitmap?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun buildAction(iconRes: Int, label: String, action: String, reqCode: Int): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(this, iconRes),
            label,
            servicePendingIntent(action, reqCode),
        ).build()

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Воспроизведение на колонке",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Управление музыкой YaJarvis в шторке и на экране блокировки"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        pollJob?.cancel()
        volumeDebounceJob?.cancel()
        immediateRefreshJob?.cancel()
        likeJob?.cancel()
        mediaSession?.let { session ->
            runCatching {
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                        .build()
                )
                session.setPlaybackToLocal(LOCAL_MEDIA_ATTRS)
                remoteVolumeAttached = false
                session.isActive = false
                session.release()
            }
        }
        mediaSession = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "media_playback"
        private const val NOTIFICATION_ID = 4100
        private const val POLL_INTERVAL_MS = 4000L
        private const val MAX_IDLE_TICKS = 3
        private const val MAX_FAIL_TICKS = 5
        private const val OUTPUTS_UNSUPPORTED_TTL_MS = 300_000L
        private const val CUSTOM_ACTION_LIKE = "com.yajarvis.launcher.media.CUSTOM_LIKE"

        private val LOCAL_MEDIA_ATTRS: AudioAttributes by lazy {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        }

        @Volatile
        private var activeInstance: MediaPlaybackService? = null

        private val uiLock = Any()
        private val activeUiTokens = mutableSetOf<Int>()

        internal fun hasActiveSpeakerUi(): Boolean = synchronized(uiLock) { activeUiTokens.isNotEmpty() }

        internal fun shouldAttachServiceRemoteVolume(
            hasActiveUi: Boolean,
            playing: Boolean?,
            paused: Boolean?,
            hardwareVolumeEnabled: Boolean,
        ): Boolean = hardwareVolumeEnabled && !hasActiveUi && playing == true && paused == false

        fun onHardwareVolumeSettingChanged() {
            activeInstance?.syncRemoteVolumeAttachment(refreshAfterReattach = true)
        }

        fun onBridgeStreamStateChanged() {
            activeInstance?.syncRemoteVolumeAttachment(refreshAfterReattach = true)
        }

        fun onSpeakerUiResumed(token: Int) {
            synchronized(uiLock) { activeUiTokens.add(token) }
            activeInstance?.syncRemoteVolumeAttachment(refreshAfterReattach = false)
        }

        fun onSpeakerUiPaused(token: Int) {
            synchronized(uiLock) { activeUiTokens.remove(token) }
            activeInstance?.syncRemoteVolumeAttachment(refreshAfterReattach = true)
        }

        fun requestImmediateRefresh() {
            activeInstance?.triggerImmediateRefresh()
        }

        const val ACTION_SYNC = "com.yajarvis.launcher.media.SYNC"
        const val ACTION_PREV = "com.yajarvis.launcher.media.PREV"
        const val ACTION_TOGGLE = "com.yajarvis.launcher.media.TOGGLE"
        const val ACTION_NEXT = "com.yajarvis.launcher.media.NEXT"
        const val ACTION_LIKE = "com.yajarvis.launcher.media.LIKE"
        data class ActiveSpeakerInfo(
            val id: String,
            val baseUrl: String,
            val name: String,
            val activeLabel: String,
            val hasNonLocalRouting: Boolean,
        )

        fun currentSpeaker(): ActiveSpeakerInfo? {
            val svc = activeInstance ?: return null
            val url = svc.baseUrl
            if (url.isBlank()) return null
            return ActiveSpeakerInfo(
                id = svc.speakerId,
                baseUrl = url,
                name = svc.speakerName,
                activeLabel = svc.outputActiveLabel.ifBlank { svc.speakerName },
                hasNonLocalRouting = svc.outputHasNonLocalRouting,
            )
        }

        const val ACTION_STOP = "com.yajarvis.launcher.media.STOP"
        const val ACTION_DISMISS = "com.yajarvis.launcher.media.DISMISS"

        const val EXTRA_SPEAKER_ID = "speaker_id"
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_SPEAKER_NAME = "speaker_name"

        private fun bridgePriorityHost(context: Context): String {
            val st = AudioBridgeService.state.value
            if (!st.connected) return ""
            if (!SecretStore(context).bridgeMediaControlsEnabled) return ""
            return st.host.trim()
        }

        private fun matchesHost(baseUrl: String, host: String): Boolean {
            if (host.isBlank() || baseUrl.isBlank()) return false
            return baseUrl.contains("://$host:", ignoreCase = true) ||
                baseUrl.endsWith("://$host", ignoreCase = true) ||
                baseUrl.equals("http://$host", ignoreCase = true)
        }

        fun syncIfPlaying(context: Context, speaker: SpeakerItem) {
            syncIfPlaying(context, speaker.id, speaker.baseUrl, speaker.displayName)
        }

        fun syncIfPlaying(context: Context, speakerId: String, baseUrl: String, speakerName: String) {
            if (!SecretStore(context).mediaNotificationEnabled || baseUrl.isBlank()) return
            val pinnedHost = bridgePriorityHost(context)
            if (pinnedHost.isNotBlank() && !matchesHost(baseUrl, pinnedHost)) return
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = ACTION_SYNC
                putExtra(EXTRA_SPEAKER_ID, speakerId)
                putExtra(EXTRA_BASE_URL, baseUrl)
                putExtra(EXTRA_SPEAKER_NAME, speakerName)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun syncSpeakerIfPlayingNow(context: Context, speakerId: String, baseUrl: String, speakerName: String) {
            val appCtx = context.applicationContext
            if (!SecretStore(appCtx).mediaNotificationEnabled || baseUrl.isBlank()) return
            val pinnedHost = bridgePriorityHost(appCtx)
            if (pinnedHost.isNotBlank() && !matchesHost(baseUrl, pinnedHost)) return
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                val quick = SpeakerApi.fetchQuickStatus(baseUrl)
                if (quick != null && quick.playing && !quick.paused) {
                    syncIfPlaying(appCtx, speakerId, baseUrl, speakerName)
                }
            }
        }

        fun stopService(context: Context) {
            runCatching {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            }
        }
    }
}
