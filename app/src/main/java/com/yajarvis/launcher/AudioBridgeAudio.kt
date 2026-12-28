package com.yajarvis.launcher

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Аудио-движок для виртуальной колонки `audio-bridge`:
 * отдельные шины `AudioTrack` для голоса, музыки (с ducking) и системных сигналов
 * плюс `AudioRecord` (16 кГц моно PCM s16le, 20 мс чанки) строго на время диалога.
 */
class AudioBridgePlayer(
    initialUsage: Int,
    private val contentType: Int,
    private val maxQueueFrames: Int = 120,
) {
    @Volatile
    private var usage: Int = initialUsage
    private val queue = LinkedBlockingQueue<Chunk>(maxQueueFrames)
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private var track: AudioTrack? = null
    private var rate = 0
    private var channels = 0
    private var trackUsage = -1
    @Volatile
    private var gain = 1.0f
    private var worker: Thread? = null

    private class Chunk(val rate: Int, val channels: Int, val pcm: ByteArray)

    fun setUsage(newUsage: Int) {
        usage = newUsage
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread(::loop, "ab-play-$usage").apply {
            isDaemon = true
            start()
        }
    }

    fun setGain(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        gain = clamped
        synchronized(lock) {
            runCatching { track?.setVolume(clamped) }
        }
    }

    fun write(sampleRate: Int, channelCount: Int, pcm: ByteArray) {
        if (!running.get()) start()
        val item = Chunk(sampleRate, channelCount, pcm)
        while (!queue.offer(item)) {
            queue.poll()
        }
    }

    fun clear() {
        queue.clear()
        synchronized(lock) {
            runCatching {
                track?.pause()
                track?.flush()
                track?.play()
            }
        }
    }

    fun stop() {
        running.set(false)
        queue.clear()
        worker?.interrupt()
        worker?.join(400)
        worker = null
        synchronized(lock) {
            releaseTrackLocked()
        }
    }

    private fun loop() {
        while (running.get()) {
            val chunk = try {
                queue.poll(100, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                continue
            } ?: continue
            val targetUsage = usage
            val t = synchronized(lock) {
                if (chunk.rate != rate || chunk.channels != channels || targetUsage != trackUsage || track == null) {
                    releaseTrackLocked()
                    track = openTrack(chunk.rate, chunk.channels, targetUsage)
                    rate = chunk.rate
                    channels = chunk.channels
                    trackUsage = targetUsage
                }
                track
            } ?: continue
            try {
                t.write(chunk.pcm, 0, chunk.pcm.size)
            } catch (_: Throwable) {
                synchronized(lock) { releaseTrackLocked() }
            }
        }
    }

    private fun openTrack(sampleRate: Int, channelCount: Int, targetUsage: Int): AudioTrack? = runCatching {
        val chMask = if (channelCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val bufBytes = maxOf(minBuf * 2, sampleRate * channelCount * 2 / 5)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(targetUsage)
                    .setContentType(contentType)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(chMask)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also {
                it.setVolume(gain)
                it.play()
            }
    }.getOrNull()

    private fun releaseTrackLocked() {
        track?.let { t ->
            runCatching {
                t.pause()
                t.flush()
                t.release()
            }
        }
        track = null
        rate = 0
        channels = 0
        trackUsage = -1
    }
}

class AudioBridgeMic(
    private val onChunk: (seq: Int, pcm: ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val recording = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        aecEnabled: Boolean = true,
        onEffectsState: ((aec: Boolean, ns: Boolean) -> Unit)? = null,
    ): Boolean {
        if (!recording.compareAndSet(false, true)) return true
        val minBuf = AudioRecord.getMinBufferSize(
            MIC_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            recording.set(false)
            onError("Не удалось инициализировать микрофон")
            return false
        }
        val source = if (aecEnabled) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val bufSize = maxOf(minBuf * 2, CHUNK_BYTES * 6)
        val rec = try {
            AudioRecord(
                source,
                MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
        } catch (se: SecurityException) {
            recording.set(false)
            onError("Нет разрешения на микрофон")
            return false
        } catch (t: Throwable) {
            recording.set(false)
            onError("Ошибка микрофона: ${t.message ?: "неизвестно"}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            recording.set(false)
            onError("Микрофон недоступен")
            return false
        }
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null
        var aecActive = false
        var nsActive = false
        if (aecEnabled) {
            val sessionId = rec.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching {
                    AcousticEchoCanceler.create(sessionId)?.also { fx ->
                        fx.enabled = true
                        aecActive = fx.enabled
                    }
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching {
                    NoiseSuppressor.create(sessionId)?.also { fx ->
                        fx.enabled = true
                        nsActive = fx.enabled
                    }
                }.getOrNull()
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = runCatching {
                    AutomaticGainControl.create(sessionId)?.also { fx ->
                        fx.enabled = true
                    }
                }.getOrNull()
            }
        }
        onEffectsState?.invoke(aecActive, nsActive)
        thread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            try {
                rec.startRecording()
                while (recording.get()) {
                    var offset = 0
                    while (offset < buf.size && recording.get()) {
                        val read = rec.read(buf, offset, buf.size - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    if (offset == buf.size && recording.get()) {
                        val n = seq.getAndIncrement() and 0xFFFF
                        onChunk(n, buf.copyOf())
                    }
                }
            } catch (_: Throwable) {
                // Stop cleanly when released.
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { rec.stop() }
                runCatching { rec.release() }
                recording.set(false)
                onEffectsState?.invoke(false, false)
            }
        }, "ab-mic").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun isRecording(): Boolean = recording.get()

    fun stop() {
        recording.set(false)
        thread?.interrupt()
        thread?.join(350)
        thread = null
    }

    companion object {
        const val MIC_RATE = 16000
        const val MIC_CHANNELS = 1
        const val CHUNK_BYTES = 640 // 20 ms @ 16 kHz mono s16le
    }
}
