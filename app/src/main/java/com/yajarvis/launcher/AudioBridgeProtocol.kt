package com.yajarvis.launcher

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Бинарный кодек кадров протокола `audio-bridge` (8- или 16-байтный LE-заголовок + PCM s16le).
 */
object AudioBridgeProtocol {
    const val HEADER_LEN = 8
    const val TS_HEADER_LEN = 16
    const val MAX_FRAME_PAYLOAD = 32768

    const val KIND_VOICE = 0x01
    const val KIND_MUSIC = 0x02
    const val KIND_CUE = 0x03
    const val KIND_MIC = 0x10
    const val KIND_MEDIA_IN = 0x11

    const val FLAG_STREAM_START = 0x01
    const val FLAG_TIMESTAMPED = 0x02

    const val MIC_FLAG_CONFIG = 0x00
    const val MIC_FLAG_SELF = 0x01
    const val MIC_FLAG_STATION = 0x02
    const val MIC_FLAG_BOTH = 0x03
    const val MIC_FLAG_ALL = 0x04

    val VALID_RATES = setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000)

    data class AudioFrame(
        val kind: Int,
        val flags: Int,
        val channels: Int,
        val rate: Int,
        val seq: Int,
        val pcm: ByteArray,
        val atUs: Long = 0L,
    )

    fun routeFlagFor(replyTarget: String): Int = when (replyTarget.trim().lowercase()) {
        "self" -> MIC_FLAG_SELF
        "station" -> MIC_FLAG_STATION
        "both" -> MIC_FLAG_BOTH
        "all" -> MIC_FLAG_ALL
        else -> MIC_FLAG_CONFIG
    }

    fun replyTargetLabel(replyTarget: String): String = when (replyTarget.trim().lowercase()) {
        "station" -> "Колонка"
        "both" -> "Обе"
        "all" -> "Колонка + виртуальные"
        else -> "Телефон"
    }

    fun packFrame(
        kind: Int,
        flags: Int,
        channels: Int,
        rate: Int,
        seq: Int,
        pcm: ByteArray,
        atUs: Long = 0L,
    ): ByteArray {
        require(channels == 1 || channels == 2) { "Unsupported channel count: $channels" }
        require(rate in VALID_RATES) { "Unsupported sample rate: $rate" }
        val align = channels * 2
        require(pcm.isNotEmpty() && pcm.size <= MAX_FRAME_PAYLOAD && pcm.size % align == 0) {
            "Invalid PCM payload length: ${pcm.size} (align $align)"
        }
        val hasTs = atUs > 0L
        val hlen = if (hasTs) TS_HEADER_LEN else HEADER_LEN
        val outFlags = if (hasTs) {
            flags or FLAG_TIMESTAMPED
        } else if (kind == KIND_MUSIC) {
            flags and FLAG_TIMESTAMPED.inv()
        } else {
            flags
        }
        val buf = ByteBuffer.allocate(hlen + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put((kind and 0xFF).toByte())
        buf.put((outFlags and 0xFF).toByte())
        buf.put((channels and 0xFF).toByte())
        buf.put(0.toByte())
        buf.putShort((rate and 0xFFFF).toShort())
        buf.putShort((seq and 0xFFFF).toShort())
        if (hasTs) {
            buf.putLong(atUs)
        }
        buf.put(pcm)
        return buf.array()
    }

    fun unpackFrame(raw: ByteArray): AudioFrame? {
        if (raw.size <= HEADER_LEN) return null
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val kind = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val channels = buf.get().toInt() and 0xFF
        buf.get() // reserved
        val rate = buf.short.toInt() and 0xFFFF
        val seq = buf.short.toInt() and 0xFFFF
        if (channels != 1 && channels != 2) return null
        if (rate !in VALID_RATES) return null
        val hasTs = kind != KIND_MIC && kind != KIND_MEDIA_IN && (flags and FLAG_TIMESTAMPED) != 0
        val hlen = if (hasTs) TS_HEADER_LEN else HEADER_LEN
        if (raw.size <= hlen) return null
        val atUs = if (hasTs) buf.long else 0L
        val pcmLen = raw.size - hlen
        val align = channels * 2
        if (pcmLen <= 0 || pcmLen > MAX_FRAME_PAYLOAD || pcmLen % align != 0) return null
        val pcm = raw.copyOfRange(hlen, raw.size)
        return AudioFrame(
            kind = kind,
            flags = flags,
            channels = channels,
            rate = rate,
            seq = seq,
            pcm = pcm,
            atUs = atUs,
        )
    }
}
