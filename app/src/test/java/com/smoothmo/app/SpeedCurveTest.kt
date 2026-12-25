package com.smoothmo.app

import org.junit.Assert.*
import org.junit.Test

class SpeedCurveTest {
    @Test fun quarterSpeedGivesFourTimesTheFrames() {
        val n = SpeedCurve.PRESETS["Smooth 4x"]!!.timeMap(1.0, 30).size
        assertTrue(n in 120..121)
    }

    @Test fun presetsMoveForwardAndSurviveShifting() {
        for (p in SpeedCurve.PRESETS.values) for (m in listOf(0f, 0.2f, 0.5f, 1f)) {
            val t = p.centeredAt(m).timeMap(3.0, 30)
            assertTrue(t.size > 1)
            for (i in 1 until t.size) assertTrue(t[i] > t[i - 1])
        }
    }

    @Test fun encodeRoundTrip() {
        val c = SpeedCurve.PRESETS["Velocity Edit"]!!
        assertEquals(c.keys, SpeedCurve.decode(c.encode()).keys)
    }
}
