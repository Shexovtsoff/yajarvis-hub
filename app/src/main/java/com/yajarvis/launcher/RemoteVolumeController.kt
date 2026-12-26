package com.yajarvis.launcher

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Routes hardware volume buttons to the active YaJarvis speaker while SpeakerWebActivity is open
 * using Android's native MediaSession + VolumeProvider remote playback API, with adaptive 5%/10%
 * step granularity and bidirectional synchronization with the WebView UI.
 */
class RemoteVolumeController(
    private val activity: Activity,
    private val baseUrl: String,
    initialTitle: String,
    private val scope: CoroutineScope,
    private val onUnauthorized: () -> Unit,
) {
    private var currentTitle: String = initialTitle.ifBlank { "YaJarvis" }
    private val uiToken: Int = System.identityHashCode(this)
    private var started: Boolean = false
    private var mediaSession: MediaSession? = null
    private var mediaController: MediaController? = null
    private var debounceJob: Job? = null
    private var refreshJob: Job? = null
    private var fallbackPollJob: Job? = null
    private val requestSeq = AtomicLong(0L)
    private var lastUnauthorizedToastAtMs: Long = 0L

    @Volatile
    private var fineSteps: Boolean = false

    @Volatile
    private var lastLocalAdjustAtMs: Long = 0L

    @Volatile
    private var lastExternalSyncAtMs: Long = 0L

    @Volatile
    private var localWriteInFlight: Boolean = false

    private var volumeProvider: VolumeProvider = createVolumeProvider(
        maxSteps = maxStepsFor(fineSteps),
        initialStep = DEFAULT_COARSE_STEP,
    )

    private fun createVolumeProvider(maxSteps: Int, initialStep: Int): VolumeProvider {
        val clamped = initialStep.coerceIn(0, maxSteps)
        return object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, maxSteps, clamped) {
            override fun onAdjustVolume(direction: Int) {
                when {
                    direction > 0 -> applyStep(currentVolume + 1, 1)
                    direction < 0 -> applyStep(currentVolume - 1, -1)
                }
            }

            override fun onSetVolumeTo(volume: Int) {
                applyStep(volume, 0)
            }
        }
    }

    fun start() {
        // Detach MediaPlaybackService's remote volume slider synchronously before attaching ours.
        MediaPlaybackService.onSpeakerUiResumed(uiToken)
        started = true
        val session = mediaSession ?: MediaSession(activity, SESSION_TAG).also { created ->
            created.setCallback(object : MediaSession.Callback() {})
            created.setPlaybackToRemote(volumeProvider)
            mediaSession = created
        }
        updateMetadata(session)
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                .build()
        )
        session.isActive = true
        val controller = MediaController(activity, session.sessionToken)
        mediaController = controller
        activity.mediaController = controller
        refreshFromSpeaker()
        startFallbackPoll()
    }

    fun stop() {
        debounceJob?.cancel()
        debounceJob = null
        refreshJob?.cancel()
        refreshJob = null
        fallbackPollJob?.cancel()
        fallbackPollJob = null
        localWriteInFlight = false
        activity.mediaController = null
        mediaController = null
        // Transition to STOPPED + local playback before releasing so SystemUI drops the slider immediately.
        mediaSession?.let { session ->
            runCatching {
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                        .build()
                )
                session.setPlaybackToLocal(LOCAL_MEDIA_ATTRS)
                session.isActive = false
                session.release()
            }
        }
        mediaSession = null
        if (started) {
            started = false
            MediaPlaybackService.onSpeakerUiPaused(uiToken)
        }
    }

    fun release() {
        stop()
    }

    fun updateTitle(title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        currentTitle = clean
        mediaSession?.let { updateMetadata(it) }
    }

    fun refreshFromSpeaker() {
        if (baseUrl.isBlank()) return
        refreshJob?.cancel()
        val seqBefore = requestSeq.get()
        refreshJob = scope.launch(Dispatchers.IO) {
            val vol = SpeakerApi.fetchSpeakerVolume(baseUrl) ?: return@launch
            withContext(Dispatchers.Main) {
                if (mediaSession == null || requestSeq.get() != seqBefore || localWriteInFlight) {
                    return@withContext
                }
                if (SystemClock.elapsedRealtime() - lastLocalAdjustAtMs < LOCAL_GUARD_MS && lastLocalAdjustAtMs > 0L) {
                    return@withContext
                }
                applyExternalScaleAndPercent(vol.percent, vol.fineSteps)
            }
        }
    }

    /**
     * Receives live volume updates observed from WebView fetch calls.
     * Safe to invoke from the JavaBridge background thread.
     */
    fun onWebVolumeUpdate(percent: Int, fineStepsHint: Boolean?, fromUserAction: Boolean) {
        scope.launch(Dispatchers.Main) {
            if (mediaSession == null) return@launch
            val now = SystemClock.elapsedRealtime()
            lastExternalSyncAtMs = now
            if (fromUserAction) {
                debounceJob?.cancel()
                debounceJob = null
                requestSeq.incrementAndGet()
                localWriteInFlight = false
                applyExternalScaleAndPercent(percent, fineStepsHint)
            } else {
                if (localWriteInFlight || (lastLocalAdjustAtMs > 0L && now - lastLocalAdjustAtMs < LOCAL_GUARD_MS)) {
                    return@launch
                }
                applyExternalScaleAndPercent(percent, fineStepsHint)
            }
        }
    }

    fun handleVolumeKeyDown(keyCode: Int): Boolean {
        val controller = mediaController ?: return false
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
            KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            else -> return false
        }
        controller.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
        return true
    }

    fun handleVolumeKeyUp(keyCode: Int): Boolean {
        if (mediaController == null) return false
        return keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
    }

    private fun startFallbackPoll() {
        fallbackPollJob?.cancel()
        if (baseUrl.isBlank()) return
        fallbackPollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(FALLBACK_POLL_MS)
                val now = SystemClock.elapsedRealtime()
                if (localWriteInFlight) continue
                if (lastLocalAdjustAtMs > 0L && now - lastLocalAdjustAtMs < LOCAL_GUARD_MS) continue
                if (lastExternalSyncAtMs > 0L && now - lastExternalSyncAtMs < EXTERNAL_SYNC_FRESH_MS) continue
                val seqBefore = requestSeq.get()
                val vol = SpeakerApi.fetchSpeakerVolume(baseUrl) ?: continue
                withContext(Dispatchers.Main) {
                    val mainNow = SystemClock.elapsedRealtime()
                    if (mediaSession == null || requestSeq.get() != seqBefore || localWriteInFlight) {
                        return@withContext
                    }
                    if (lastLocalAdjustAtMs > 0L && mainNow - lastLocalAdjustAtMs < LOCAL_GUARD_MS) {
                        return@withContext
                    }
                    applyExternalScaleAndPercent(vol.percent, vol.fineSteps)
                }
            }
        }
    }

    private fun applyExternalScaleAndPercent(percent: Int, newFineSteps: Boolean?) {
        val clampedPct = percent.coerceIn(0, 100)
        if (newFineSteps != null && newFineSteps != fineSteps) {
            fineSteps = newFineSteps
            val newProvider = createVolumeProvider(
                maxSteps = maxStepsFor(fineSteps),
                initialStep = percentToStep(clampedPct, fineSteps),
            )
            volumeProvider = newProvider
            mediaSession?.setPlaybackToRemote(newProvider)
        } else {
            volumeProvider.currentVolume = percentToStep(clampedPct, fineSteps)
        }
    }

    private fun updateMetadata(session: MediaSession) {
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "YaJarvis")
                .build()
        )
    }

    private fun applyStep(rawStep: Int, direction: Int) {
        val usedFine = fineSteps
        val prevPercent = stepToPercent(volumeProvider.currentVolume, usedFine)
        val step = rawStep.coerceIn(0, maxStepsFor(usedFine))
        val targetPercent = stepToPercent(step, usedFine)
        volumeProvider.currentVolume = step
        lastLocalAdjustAtMs = SystemClock.elapsedRealtime()
        localWriteInFlight = true
        val seq = requestSeq.incrementAndGet()
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            delay(DEBOUNCE_MS)
            val store = SecretStore(activity)
            val syncAll = store.syncAllVolumeEnabled
            val allSpeakers = if (syncAll) store.loadSavedSpeakers() else emptyList()
            when (val result = SpeakerApi.setVolumeWithOptionalSync(baseUrl, targetPercent, syncAll, allSpeakers, button = true)) {
                is VolumeSetResult.Ok -> {
                    val serverPct = result.volume.percent
                    val serverRoundedOddFine =
                        usedFine && targetPercent % 10 != 0 && serverPct % 10 == 0 && serverPct != targetPercent
                    if (serverRoundedOddFine) {
                        var finalPct = serverPct
                        if (direction < 0 && serverPct == prevPercent && prevPercent >= 10) {
                            val fallbackPct = (prevPercent - 10).coerceAtLeast(0)
                            val fallback = SpeakerApi.setVolumeWithOptionalSync(baseUrl, fallbackPct, syncAll, allSpeakers, button = true)
                            if (fallback is VolumeSetResult.Ok) {
                                finalPct = fallback.volume.percent
                            }
                        }
                        withContext(Dispatchers.Main) {
                            if (seq == requestSeq.get()) {
                                localWriteInFlight = false
                                lastLocalAdjustAtMs = SystemClock.elapsedRealtime()
                                if (mediaSession != null) {
                                    applyExternalScaleAndPercent(finalPct, newFineSteps = false)
                                }
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            if (seq == requestSeq.get()) {
                                localWriteInFlight = false
                                lastLocalAdjustAtMs = SystemClock.elapsedRealtime()
                                if (mediaSession != null) {
                                    volumeProvider.currentVolume = percentToStep(serverPct, fineSteps)
                                }
                            }
                        }
                    }
                }
                VolumeSetResult.Unauthorized -> {
                    if (seq == requestSeq.get()) {
                        localWriteInFlight = false
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUnauthorizedToastAtMs >= UNAUTHORIZED_THROTTLE_MS) {
                        lastUnauthorizedToastAtMs = now
                        withContext(Dispatchers.Main) { onUnauthorized() }
                    }
                }
                VolumeSetResult.Error -> {
                    if (seq == requestSeq.get()) {
                        localWriteInFlight = false
                    }
                    // Keep optimistic HUD value temporarily; next refresh will reconcile.
                }
            }
        }
    }

    companion object {
        internal const val COARSE_MAX_STEPS = 10
        internal const val FINE_MAX_STEPS = 20
        private const val DEFAULT_COARSE_STEP = 5
        private const val DEBOUNCE_MS = 120L
        private const val LOCAL_GUARD_MS = 1500L
        private const val FALLBACK_POLL_MS = 3000L
        private const val EXTERNAL_SYNC_FRESH_MS = 2500L
        private const val UNAUTHORIZED_THROTTLE_MS = 5000L
        private const val SESSION_TAG = "YaJarvisSpeakerVolume"

        private val LOCAL_MEDIA_ATTRS: AudioAttributes by lazy {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        }

        internal fun maxStepsFor(fineSteps: Boolean): Int =
            if (fineSteps) FINE_MAX_STEPS else COARSE_MAX_STEPS

        internal fun percentToStep(percent: Int, fineSteps: Boolean): Int {
            val clamped = percent.coerceIn(0, 100)
            return if (fineSteps) {
                ((clamped + 2) / 5).coerceIn(0, FINE_MAX_STEPS)
            } else {
                ((clamped + 5) / 10).coerceIn(0, COARSE_MAX_STEPS)
            }
        }

        internal fun stepToPercent(step: Int, fineSteps: Boolean): Int =
            if (fineSteps) {
                step.coerceIn(0, FINE_MAX_STEPS) * 5
            } else {
                step.coerceIn(0, COARSE_MAX_STEPS) * 10
            }
    }
}
