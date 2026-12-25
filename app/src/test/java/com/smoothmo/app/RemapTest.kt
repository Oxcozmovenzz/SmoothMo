package com.smoothmo.app

import org.junit.Assert.*
import org.junit.Test

class RemapTest {
    @Test fun microwaveGoesStartPeakStart() {
        val t = Remap.PRESETS["Microwave"]!!.timeMap(0.5, 2.7, 60)
        assertEquals(0.0, t.first(), 1e-4)
        assertEquals(0.5, t.maxOf { it }, 1e-3)
        assertEquals(0.0, t.last(), 1e-4)
    }

    @Test fun easingShapes() {
        assertEquals(0.3f, Ease.LINEAR.at(0.3f), 1e-4f)
        assertEquals(0.5f, Ease.SMOOTH.at(0.5f), 1e-4f)
    }

    @Test fun speedChangesOnlyThatSegment() {
        val r = Remap.PRESETS["Microwave"]!!
        val slower = r.withSpeed(1, r.speed(1) / 2)
        assertEquals(r.speed(0), slower.speed(0), 1e-3f)
        assertEquals(r.speed(1) / 2, slower.speed(1), 1e-3f)
        assertEquals(6f, slower.length, 1e-3f)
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
