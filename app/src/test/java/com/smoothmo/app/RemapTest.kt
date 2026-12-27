package com.smoothmo.app

import org.junit.Assert.*
import org.junit.Test

class RemapTest {
    @Test fun microwaveGoesStartPeakStart() {
        val t = Remap.PRESETS["Microwave"]!!.timeMap(0.5, 2.7, 60)
        assertEquals(0.0, t.first(), 1e-4)
        assertEquals(0.25, t.maxOf { it }, 1e-3)
        assertEquals(0.0, t.last(), 1e-4)
    }

    @Test fun easingShapes() {
        assertEquals(0.3f, Ease.LINEAR.at(0.3f), 1e-4f)
        assertEquals(0.5f, Ease.SMOOTH.at(0.5f), 1e-4f)
    }

    @Test fun microwaveIsFastAtTheEndsAndSlowAtThePeak() {
        val r = Remap.PRESETS["Microwave"]!!
        assertEquals(1f, r.length, 0f)
        val t = r.timeMap(1.0, 1.0, 100)
        assertTrue(t[10] - t[0] > 4 * (t[49] - t[39]))
        assertTrue(t[89] - t[99] > 4 * (t[50] - t[60]))
    }

    @Test fun speedPresetsNeverRunBackwards() {
        for (name in listOf("Montage", "Hero", "Bullet", "Jump Cut", "Flash In", "Flash Out")) {
            val t = Remap.PRESETS[name]!!.timeMap(1.0, 3.0, 60)
            for (i in 1 until t.size) assertTrue(name, t[i] >= t[i - 1] - 1e-4)
        }
    }

    @Test fun presetsStayInsideTheClipAndRoundTrip() {
        for (p in Remap.PRESETS.values) {
            assertTrue(p.timeMap(1.0, 3.0, 30).all { it in 0.0..1.0 })
            assertEquals(p, Remap.decode(p.encode()))
        }
    }
}
