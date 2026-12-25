package com.smoothmo.app

import org.junit.Assert.*
import org.junit.Test

class SpeedCurveTest {
    @Test fun quarterSpeedGivesFourTimesTheFrames() {
        val n = SpeedCurve.PRESETS["Smooth 25%"]!!.timeMap(1.0, 30).size
        assertTrue(n in 120..121)
    }

    @Test fun presetsMoveForwardAndSurviveShifting() {
        for (p in SpeedCurve.PRESETS.values) for (m in listOf(0f, 0.2f, 0.5f, 1f)) {
            val t = p.centeredAt(m).timeMap(3.0, 30)
            assertTrue(t.size > 1)
            assertTrue(t.all { it in 0.0..3.0 })
            if (p.motion == Motion.FORWARD) for (i in 1 until t.size) assertTrue(t[i] > t[i - 1])
        }
    }

    @Test fun reverseRunsBackwards() {
        val t = SpeedCurve.flat(0.5f).with(Motion.REVERSE).timeMap(2.0, 30)
        assertEquals(2.0, t.first(), 1e-9)
        for (i in 1 until t.size) assertTrue(t[i] < t[i - 1])
    }

    @Test fun microwaveGoesStartPeakStart() {
        val t = SpeedCurve.flat(1f).microwaveMap(1.0, 60, 120, 2)
        assertEquals(60, t.size)
        assertEquals(0.0, t[0], 1e-9)
        assertEquals(1.0, t[15], 1e-9)
        assertEquals(0.0, t[30], 1e-9)
        assertTrue(t[1] - t[0] > 5 * (t[15] - t[14])) // fast on the beat, slow at the peak
    }

    @Test fun oldSavedPresetsStillLoad() {
        assertEquals(Motion.FORWARD, SpeedCurve.decode("0.0,1.0;1.0,0.5").motion)
    }

    @Test fun encodeRoundTrip() {
        val c = SpeedCurve.PRESETS["Microwave"]!!
        val back = SpeedCurve.decode(c.encode())
        assertEquals(c.keys, back.keys)
        assertEquals(c.motion, back.motion)
    }
}
