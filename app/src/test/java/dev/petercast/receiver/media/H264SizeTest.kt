package dev.petercast.receiver.media

import org.junit.Assert.assertEquals
import org.junit.Test

/** Dimensioni lette dall'SPS (stream reali generati con x264, profili baseline e high, con e senza cropping). */
class H264SizeTest {
    private val cases = listOf(
        Triple("0000016742c032da011004b797c044000003000400000300f03c60ca8000", 1080, 2400), // 1080x2400 baseline
        Triple("00000167640032acd94044012de5f0110000030001000003003c0f18319600", 1080, 2400), // 1080x2400 high
        Triple("0000016742c01fda014016ec0440000003004000000f03c60ca800", 1280, 720), // 1280x720 baseline
        Triple("0000016764001facd9405005bb0110000003001000000303c0f183196000", 1280, 720), // 1280x720 high
        Triple("0000016742c028da01e0089f970110000003001000000303c0f1832a00", 1920, 1080), // 1920x1080 baseline
        Triple("00000167640028acd940780227e5c044000003000400000300f03c60c65800", 1920, 1080), // 1920x1080 high
        Triple("0000016742c01fda07c089e6970110000003001000000303c0f1832a00", 486, 1080), // 486x1080 baseline
        Triple("0000016764001facd941f02279a5c044000003000400000300f03c60c65800", 486, 1080), // 486x1080 high
        Triple("0000016742c028da03603c6c0440000003004000000f03c60ca800", 864, 1920), // 864x1920 baseline
        Triple("00000167640028acd940d80f1b0110000003001000000303c0f183196000", 864, 1920), // 864x1920 high
    )

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun readsVisibleSizeFromSps() {
        for ((h, w, ht) in cases) {
            assertEquals("SPS $h", w to ht, H264.spsSize(hex(h)))
            assertEquals("SPS con start code a 4 byte", w to ht, H264.spsSize(hex("00$h")))
        }
    }

    @Test fun garbageIsNull() {
        assertEquals(null, H264.spsSize(byteArrayOf(0, 0, 0, 1, 0x67)))
        assertEquals(null, H264.spsSize(ByteArray(0)))
    }
}
