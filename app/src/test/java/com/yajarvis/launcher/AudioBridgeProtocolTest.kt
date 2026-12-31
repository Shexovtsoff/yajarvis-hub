package com.yajarvis.launcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AudioBridgeProtocolTest {
    @Test
    fun packAndUnpackVoiceFrame() {
        val pcm = ByteArray(640) { it.toByte() }
        val packed = AudioBridgeProtocol.packFrame(
            kind = AudioBridgeProtocol.KIND_VOICE,
            flags = AudioBridgeProtocol.FLAG_STREAM_START,
            channels = 1,
            rate = 16000,
            seq = 42,
            pcm = pcm,
        )
        assertEquals(AudioBridgeProtocol.HEADER_LEN + pcm.size, packed.size)
        val frame = AudioBridgeProtocol.unpackFrame(packed)
        assertNotNull(frame)
        assertEquals(AudioBridgeProtocol.KIND_VOICE, frame!!.kind)
        assertEquals(1, frame.channels)
        assertEquals(16000, frame.rate)
        assertEquals(42, frame.seq)
        assertEquals(0L, frame.atUs)
        assertArrayEquals(pcm, frame.pcm)
    }

    @Test
    fun packAndUnpackTimestampedMusicFrame() {
        val pcm = ByteArray(3840) { (it * 3).toByte() }
        val ts = 987654321012L
        val packed = AudioBridgeProtocol.packFrame(
            kind = AudioBridgeProtocol.KIND_MUSIC,
            flags = 0,
            channels = 2,
            rate = 48000,
            seq = 7,
            pcm = pcm,
            atUs = ts,
        )
        assertEquals(AudioBridgeProtocol.TS_HEADER_LEN + pcm.size, packed.size)
        val frame = AudioBridgeProtocol.unpackFrame(packed)
        assertNotNull(frame)
        assertEquals(AudioBridgeProtocol.KIND_MUSIC, frame!!.kind)
        assertEquals(2, frame.channels)
        assertEquals(48000, frame.rate)
        assertEquals(ts, frame.atUs)
        assertArrayEquals(pcm, frame.pcm)
    }

    @Test
    fun rejectsInvalidFrames() {
        assertNull(AudioBridgeProtocol.unpackFrame(ByteArray(4)))
        assertNull(AudioBridgeProtocol.unpackFrame(ByteArray(AudioBridgeProtocol.HEADER_LEN)))
        // Misaligned stereo payload (5 bytes % 4 != 0)
        val bad = ByteArray(AudioBridgeProtocol.HEADER_LEN + 5)
        bad[0] = AudioBridgeProtocol.KIND_MUSIC.toByte()
        bad[2] = 2
        bad[4] = 0x80.toByte()
        bad[5] = 0xBB.toByte() // 48000 LE
        assertNull(AudioBridgeProtocol.unpackFrame(bad))
    }

    @Test
    fun packAndUnpackMediaInFrame() {
        val pcm = ByteArray(3840) { (it and 0x7F).toByte() }
        val packed = AudioBridgeProtocol.packFrame(
            kind = AudioBridgeProtocol.KIND_MEDIA_IN,
            flags = 0,
            channels = 2,
            rate = 48000,
            seq = 123,
            pcm = pcm,
        )
        assertEquals(AudioBridgeProtocol.HEADER_LEN + pcm.size, packed.size)
        val frame = AudioBridgeProtocol.unpackFrame(packed)
        assertNotNull(frame)
        assertEquals(AudioBridgeProtocol.KIND_MEDIA_IN, frame!!.kind)
        assertEquals(2, frame.channels)
        assertEquals(48000, frame.rate)
        assertEquals(123, frame.seq)
        assertEquals(0L, frame.atUs)
        assertArrayEquals(pcm, frame.pcm)
    }

    @Test
    fun routeFlagsMatchProtocol() {
        assertEquals(AudioBridgeProtocol.MIC_FLAG_SELF, AudioBridgeProtocol.routeFlagFor("self"))
        assertEquals(AudioBridgeProtocol.MIC_FLAG_STATION, AudioBridgeProtocol.routeFlagFor("station"))
        assertEquals(AudioBridgeProtocol.MIC_FLAG_BOTH, AudioBridgeProtocol.routeFlagFor("both"))
        assertEquals(AudioBridgeProtocol.MIC_FLAG_ALL, AudioBridgeProtocol.routeFlagFor("all"))
        assertEquals(AudioBridgeProtocol.MIC_FLAG_CONFIG, AudioBridgeProtocol.routeFlagFor("unknown"))
    }
}
