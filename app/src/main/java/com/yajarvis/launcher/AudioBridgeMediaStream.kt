package com.yajarvis.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Захват системного звука телефона (Android 10+ AudioPlaybackCapture) в формат
 * 48 кГц стерео PCM s16le (20 мс / 3840 байт на кадр) для передачи в `audio-bridge`
 * как поток `KIND_MEDIA_IN (0x11)`. Собственный звук приложения исключается через `excludeUid`.
 */
class AudioBridgeMediaStream(
    private val onChunk: (seq: Int, pcm: ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    private val onStoppedBySystem: () -> Unit,
) {
    private val active = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private var thread: Thread? = null
    @Volatile
    private var projection: MediaProjection? = null
    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null

    fun isActive(): Boolean = active.get()

    @SuppressLint("MissingPermission")
    fun start(context: Context, resultCode: Int, data: Intent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onError("Трансляция звука телефона требует Android 10 и выше")
            return false
        }
        if (!active.compareAndSet(false, true)) return true

        val mgr = context.getSystemService(MediaProjectionManager::class.java)
        if (mgr == null) {
            active.set(false)
            onError("MediaProjection недоступен на этом устройстве")
            return false
        }
        val mp = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull()
        if (mp == null) {
            active.set(false)
            onError("Не удалось получить доступ к звуку системы")
            return false
        }
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (active.getAndSet(false)) {
                    thread?.interrupt()
                    onStoppedBySystem()
                }
            }
        }
        // На Android 14+ callback нужно регистрировать до создания захвата.
        mp.registerCallback(cb, Handler(Looper.getMainLooper()))
        projection = mp
        projectionCallback = cb

        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
        } catch (t: Throwable) {
            stopInternal(stopProjection = true)
            onError("Ошибка настройки захвата звука: ${t.message ?: "неизвестно"}")
            return false
        }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(STREAM_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            STREAM_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufBytes = maxOf(if (minBuf > 0) minBuf * 2 else 0, CHUNK_BYTES * 8)

        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufBytes)
                .build()
        } catch (t: Throwable) {
            stopInternal(stopProjection = true)
            onError("Не удалось открыть захват звука: ${t.message ?: "неизвестно"}")
            return false
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            stopInternal(stopProjection = true)
            onError("Захват звука не инициализирован")
            return false
        }

        thread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            val silence = ByteArray(CHUNK_BYTES)
            var lastFrameNs = System.nanoTime()
            try {
                rec.startRecording()
                while (active.get()) {
                    var offset = 0
                    while (offset < buf.size && active.get()) {
                        val read = rec.read(buf, offset, buf.size - offset, AudioRecord.READ_BLOCKING)
                        if (read < 0) {
                            break
                        }
                        if (read == 0) {
                            // Пауза между треками: не даём сработать idle-таймауту на колонке.
                            val now = System.nanoTime()
                            if (now - lastFrameNs >= 200_000_000L) {
                                lastFrameNs = now
                                val n = seq.getAndIncrement() and 0xFFFF
                                onChunk(n, silence)
                            }
                            try {
                                Thread.sleep(20)
                            } catch (_: InterruptedException) {
                                break
                            }
                        } else {
                            offset += read
                        }
                    }
                    if (offset == buf.size && active.get()) {
                        lastFrameNs = System.nanoTime()
                        val n = seq.getAndIncrement() and 0xFFFF
                        onChunk(n, buf.copyOf())
                    }
                }
            } catch (_: Throwable) {
                // Остановка по Interrupt / закрытию projection.
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                stopInternal(stopProjection = true)
            }
        }, "ab-media-in").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        val wasActive = active.getAndSet(false)
        thread?.interrupt()
        thread?.join(450)
        thread = null
        if (wasActive || projection != null) {
            stopInternal(stopProjection = true)
        }
    }

    private fun stopInternal(stopProjection: Boolean) {
        active.set(false)
        val mp = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (mp != null) {
            if (cb != null) {
                runCatching { mp.unregisterCallback(cb) }
            }
            if (stopProjection) {
                runCatching { mp.stop() }
            }
        }
    }

    companion object {
        const val STREAM_RATE = 48000
        const val STREAM_CHANNELS = 2
        const val CHUNK_BYTES = 3840 // 20 мс @ 48 кГц стерео s16le
    }
}
