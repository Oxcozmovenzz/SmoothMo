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

    @Test fun presetsStayInsideTheClipAndRoundTrip() {
        for (p in Remap.PRESETS.values) {
            assertTrue(p.timeMap(1.0, 3.0, 30).all { it in 0.0..1.0 })
            assertEquals(p, Remap.decode(p.encode()))
        }
    }
}
