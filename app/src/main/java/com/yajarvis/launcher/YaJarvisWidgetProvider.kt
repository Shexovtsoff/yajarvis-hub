package com.yajarvis.launcher

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class YaJarvisWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        scope.launch {
            try {
                for (id in appWidgetIds) {
                    refreshWidget(context, appWidgetManager, id)
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val store = SecretStore(context)
        for (id in appWidgetIds) {
            store.removeWidgetSpeaker(id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action !in CONTROL_ACTIONS) return
        val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val manager = AppWidgetManager.getInstance(context)
        val targetIds = if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            intArrayOf(widgetId)
        } else {
            manager.getAppWidgetIds(ComponentName(context, YaJarvisWidgetProvider::class.java))
        }
        if (targetIds.isEmpty()) return

        val pending = goAsync()
        scope.launch {
            try {
                if (action == ACTION_REFRESH) {
                    for (id in targetIds) {
                        refreshWidget(context, manager, id)
                    }
                } else if (targetIds.size == 1) {
                    val speaker = resolveSpeaker(context, targetIds[0])
                    if (speaker != null) {
                        executeAction(context, speaker.baseUrl, action)
                    }
                    refreshWidget(context, manager, targetIds[0])
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun executeAction(context: Context, baseUrl: String, action: String) {
        when (action) {
            ACTION_PLAY_PAUSE -> {
                val st = SpeakerApi.fetchQuickStatus(baseUrl)
                val op = if (st != null && st.playing && !st.paused) "pause" else "resume"
                SpeakerApi.sendMusicAction(baseUrl, op)
                delay(200L)
            }
            ACTION_PREV -> {
                SpeakerApi.sendMusicAction(baseUrl, "prev")
                delay(250L)
            }
            ACTION_NEXT -> {
                SpeakerApi.sendMusicAction(baseUrl, "next")
                delay(250L)
            }
            ACTION_STOP -> {
                SpeakerApi.sendStop(baseUrl)
                delay(200L)
            }
            ACTION_LIKE -> {
                val snap = SpeakerApi.fetchMusicSnapshot(baseUrl)
                if (snap != null && snap.canLike) {
                    SpeakerApi.setTrackLike(baseUrl, snap, !snap.liked)
                    delay(250L)
                }
            }
            ACTION_VOL_DOWN, ACTION_VOL_UP -> {
                val vol = SpeakerApi.fetchSpeakerVolume(baseUrl) ?: return
                val step = if (vol.fineSteps == true) 5 else 10
                val delta = if (action == ACTION_VOL_UP) step else -step
                val target = (vol.percent + delta).coerceIn(0, 100)
                val store = SecretStore(context)
                val syncAll = store.syncAllVolumeEnabled
                val allSpeakers = if (syncAll) store.loadSavedSpeakers() else emptyList()
                SpeakerApi.setVolumeWithOptionalSync(baseUrl, target, syncAll, allSpeakers, button = true)
                delay(120L)
            }
        }
    }

    private data class CachedCover(
        val key: String,
        val bitmap: Bitmap,
        val panelColor: Int,
    )

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var cachedCover: CachedCover? = null

        private val unsupportedOutputsUntilMs = ConcurrentHashMap<String, Long>()
        private const val UNSUPPORTED_CACHE_MS = 300_000L

        fun clearUnsupportedCache(speakerId: String) {
            unsupportedOutputsUntilMs.remove(speakerId)
        }

        const val EXTRA_WIDGET_ID = "widget_id"
        const val ACTION_REFRESH = "com.yajarvis.launcher.widget.REFRESH"
        const val ACTION_PLAY_PAUSE = "com.yajarvis.launcher.widget.PLAY_PAUSE"
        const val ACTION_PREV = "com.yajarvis.launcher.widget.PREV"
        const val ACTION_NEXT = "com.yajarvis.launcher.widget.NEXT"
        const val ACTION_STOP = "com.yajarvis.launcher.widget.STOP"
        const val ACTION_LIKE = "com.yajarvis.launcher.widget.LIKE"
        const val ACTION_VOL_DOWN = "com.yajarvis.launcher.widget.VOL_DOWN"
        const val ACTION_VOL_UP = "com.yajarvis.launcher.widget.VOL_UP"

        private val CONTROL_ACTIONS = setOf(
            ACTION_REFRESH,
            ACTION_PLAY_PAUSE,
            ACTION_PREV,
            ACTION_NEXT,
            ACTION_STOP,
            ACTION_LIKE,
            ACTION_VOL_DOWN,
            ACTION_VOL_UP,
        )

        fun requestRefreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, YaJarvisWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val intent = Intent(context, YaJarvisWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            context.sendBroadcast(intent)
        }

        fun resolveSpeaker(context: Context, appWidgetId: Int): SpeakerItem? {
            val store = SecretStore(context)
            val saved = store.loadSavedSpeakers()
            if (saved.isEmpty()) return null
            val chosenId = store.getWidgetSpeakerId(appWidgetId)
            return saved.firstOrNull { it.id == chosenId } ?: saved.firstOrNull()
        }

        fun refreshWidget(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_speaker)
            val speaker = resolveSpeaker(context, appWidgetId)
            val density = context.resources.displayMetrics.density
            val defaultPanelColor = ContextCompat.getColor(context, R.color.yj_card)
            val placeholderPadPx = (14f * density).toInt()

            if (speaker == null) {
                views.setTextViewText(R.id.tvWidgetTrack, "Откройте YaJarvis Hub")
                views.setImageViewResource(R.id.btnWidgetPlayPause, R.drawable.ic_play)
                views.setViewVisibility(R.id.btnWidgetLike, View.INVISIBLE)
                views.setViewVisibility(R.id.btnWidgetSyncVol, View.GONE)
                views.setViewVisibility(R.id.btnWidgetOutputs, View.GONE)
                views.setViewPadding(R.id.ivWidgetCover, placeholderPadPx, placeholderPadPx, placeholderPadPx, placeholderPadPx)
                views.setImageViewResource(R.id.ivWidgetCover, R.drawable.ic_launcher_round_art)
                views.setInt(R.id.ivWidgetPanelBg, "setColorFilter", defaultPanelColor)

                val openMain = PendingIntent.getActivity(
                    context,
                    appWidgetId * 16 + 0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                views.setOnClickPendingIntent(R.id.ivWidgetCover, openMain)
                views.setOnClickPendingIntent(R.id.tvWidgetTrack, openMain)
                manager.updateAppWidget(appWidgetId, views)
                return
            }

            val online = SpeakerApi.probePanel(speaker.ip, speaker.port)
            val quick = if (online) SpeakerApi.fetchQuickStatus(speaker.baseUrl) else null
            val snap = if (online && quick != null) SpeakerApi.fetchMusicSnapshot(speaker.baseUrl) else null
            val displayName = speaker.displayName
            val isPlaying = (quick != null && quick.playing && !quick.paused) ||
                (snap != null && snap.playing && !snap.paused)
            val isPaused = (quick?.paused == true) || (snap?.paused == true)
            val mediaActive = isPlaying || isPaused
            val trackTitle = quick?.trackTitle?.takeIf { it.isNotBlank() } ?: snap?.title.orEmpty()
            val trackAuthor = quick?.trackAuthor?.takeIf { it.isNotBlank() } ?: snap?.author.orEmpty()

            views.setImageViewResource(R.id.btnWidgetPlayPause, if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)

            val artCacheKey = if (mediaActive && snap != null && (snap.artUrl.isNotBlank() || snap.fallbackArtUrl.isNotBlank())) {
                "${snap.artUrl}|${snap.fallbackArtUrl}"
            } else ""
            val coverPx = (76f * density).toInt().coerceIn(128, 256)
            val coverRadiusPx = 28f * density
            val coverEntry = if (artCacheKey.isNotBlank() && snap != null) {
                val cached = cachedCover
                if (cached != null && cached.key == artCacheKey && !cached.bitmap.isRecycled) {
                    cached
                } else {
                    CoverArtLoader.loadBitmap(
                        artUrl = snap.artUrl,
                        speakerBaseUrl = speaker.baseUrl,
                        maxSizePx = coverPx,
                        cornerRadiusPx = coverRadiusPx,
                        fallbackArtUrl = snap.fallbackArtUrl,
                        leftCornersOnly = true,
                    )?.let { bmp ->
                        val color = CoverArtLoader.panelColorFrom(bmp)
                        CachedCover(artCacheKey, bmp, color).also { cachedCover = it }
                    }
                }
            } else null

            if (coverEntry != null) {
                views.setViewPadding(R.id.ivWidgetCover, 0, 0, 0, 0)
                views.setImageViewBitmap(R.id.ivWidgetCover, coverEntry.bitmap)
                views.setInt(R.id.ivWidgetPanelBg, "setColorFilter", coverEntry.panelColor)
            } else {
                views.setViewPadding(R.id.ivWidgetCover, placeholderPadPx, placeholderPadPx, placeholderPadPx, placeholderPadPx)
                views.setImageViewResource(R.id.ivWidgetCover, R.drawable.ic_launcher_round_art)
                views.setInt(R.id.ivWidgetPanelBg, "setColorFilter", defaultPanelColor)
            }

            val trackText: CharSequence = when {
                !online -> "$displayName · не в сети"
                quick == null -> "$displayName · войдите в панель"
                quick.timersRinging -> "Звенит будильник"
                mediaActive && trackTitle.isNotBlank() -> formatTitleAuthor(trackTitle, trackAuthor)
                isPlaying -> "Играет музыка"
                isPaused -> "Пауза"
                quick.talking -> "Идёт разговор"
                else -> "$displayName · не играет"
            }
            views.setTextViewText(R.id.tvWidgetTrack, trackText)

            if (snap != null && snap.canLike) {
                views.setViewVisibility(R.id.btnWidgetLike, View.VISIBLE)
                views.setImageViewResource(
                    R.id.btnWidgetLike,
                    if (snap.liked) R.drawable.ic_thumb_up_filled else R.drawable.ic_thumb_up_outline,
                )
            } else {
                views.setViewVisibility(R.id.btnWidgetLike, View.INVISIBLE)
            }

            val store = SecretStore(context)
            views.setViewVisibility(R.id.btnWidgetSyncVol, View.VISIBLE)
            val syncTint = if (store.syncAllVolumeEnabled) {
                ContextCompat.getColor(context, R.color.yj_acc_ink)
            } else {
                0xCCFFFFFF.toInt()
            }
            views.setInt(R.id.btnWidgetSyncVol, "setColorFilter", syncTint)
            val mixerPi = PendingIntent.getActivity(
                context,
                appWidgetId * 16 + 10,
                VolumeMixerActivity.createIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.btnWidgetSyncVol, mixerPi)

            val nowMs = SystemClock.elapsedRealtime()
            val suppressUntil = unsupportedOutputsUntilMs[speaker.id] ?: 0L
            val outRes = if (online && quick != null && nowMs >= suppressUntil) {
                SpeakerApi.fetchOutputsSnapshot(speaker.baseUrl)
            } else null
            if (outRes is OutputsFetchResult.Supported && outRes.snapshot.canShowPicker) {
                unsupportedOutputsUntilMs.remove(speaker.id)
                views.setViewVisibility(R.id.btnWidgetOutputs, View.VISIBLE)
                val tint = if (outRes.snapshot.hasNonLocalRouting) {
                    ContextCompat.getColor(context, R.color.yj_acc_ink)
                } else {
                    0xCCFFFFFF.toInt()
                }
                views.setInt(R.id.btnWidgetOutputs, "setColorFilter", tint)
                val outputsIntent = OutputPickerActivity.createIntent(
                    context,
                    speaker.id,
                    speaker.baseUrl,
                    displayName,
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                val outputsPi = PendingIntent.getActivity(
                    context,
                    appWidgetId * 16 + 9,
                    outputsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                views.setOnClickPendingIntent(R.id.btnWidgetOutputs, outputsPi)
            } else {
                if (outRes === OutputsFetchResult.Unsupported) {
                    unsupportedOutputsUntilMs[speaker.id] = nowMs + UNSUPPORTED_CACHE_MS
                }
                views.setViewVisibility(R.id.btnWidgetOutputs, View.GONE)
            }

            val openSpeakerIntent = Intent(context, SpeakerWebActivity::class.java).apply {
                putExtra(SpeakerWebActivity.EXTRA_ID, speaker.id)
                putExtra(SpeakerWebActivity.EXTRA_URL, speaker.baseUrl)
                putExtra(SpeakerWebActivity.EXTRA_TITLE, displayName)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val openSpeakerPi = PendingIntent.getActivity(
                context,
                appWidgetId * 16 + 0,
                openSpeakerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.ivWidgetCover, openSpeakerPi)
            views.setOnClickPendingIntent(R.id.tvWidgetTrack, openSpeakerPi)
            views.setOnClickPendingIntent(R.id.btnWidgetStop, actionPi(context, appWidgetId, ACTION_STOP, 7))
            views.setOnClickPendingIntent(R.id.btnWidgetPrev, actionPi(context, appWidgetId, ACTION_PREV, 2))
            views.setOnClickPendingIntent(R.id.btnWidgetPlayPause, actionPi(context, appWidgetId, ACTION_PLAY_PAUSE, 3))
            views.setOnClickPendingIntent(R.id.btnWidgetNext, actionPi(context, appWidgetId, ACTION_NEXT, 4))
            views.setOnClickPendingIntent(R.id.btnWidgetLike, actionPi(context, appWidgetId, ACTION_LIKE, 8))

            manager.updateAppWidget(appWidgetId, views)
        }

        private fun formatTitleAuthor(title: String, author: String): CharSequence {
            if (author.isBlank()) return title
            val sb = SpannableStringBuilder(title)
            val start = sb.length
            sb.append(" – ").append(author)
            sb.setSpan(
                ForegroundColorSpan(0xB3FFFFFF.toInt()),
                start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            return sb
        }

        private fun actionPi(context: Context, appWidgetId: Int, action: String, code: Int): PendingIntent {
            val intent = Intent(context, YaJarvisWidgetProvider::class.java).apply {
                this.action = action
                putExtra(EXTRA_WIDGET_ID, appWidgetId)
            }
            return PendingIntent.getBroadcast(
                context,
                appWidgetId * 16 + code,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
