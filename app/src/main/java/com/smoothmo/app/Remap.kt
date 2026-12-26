package com.smoothmo.app

/** Cubic bezier easing between two keyframes, the two handles in 0..1 segment space. */
data class Ease(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    fun at(p: Float): Float {
        var lo = 0f
        var hi = 1f
        repeat(30) {
            val mid = (lo + hi) / 2
            if (bez(mid, x1, x2) < p) lo = mid else hi = mid
        }
        return bez((lo + hi) / 2, y1, y2)
    }

    private fun bez(u: Float, a: Float, b: Float): Float {
        val r = 1 - u
        return 3 * r * r * u * a + 3 * r * u * u * b + u * u * u
    }

    companion object {
        val LINEAR = Ease(0f, 0f, 1f, 1f)
        val SMOOTH = Ease(0.5f, 0f, 0.5f, 1f)
        val SOFT = Ease(0.33f, 0f, 0.67f, 1f)
        val IN = Ease(0.6f, 0f, 1f, 1f)
        val OUT = Ease(0f, 0f, 0.4f, 1f)
        val SHARP = Ease(0.85f, 0f, 0.15f, 1f)
        val OVERSHOOT = Ease(0.35f, -0.15f, 0.65f, 1.15f)
        val ALL = listOf(LINEAR, SMOOTH, SOFT, IN, OUT, SHARP, OVERSHOOT)
    }
}

/** t = position on the output timeline, v = position in the source clip, both 0..1. */
data class Key(val t: Float, val v: Float, val ease: Ease = Ease.SMOOTH)

/** A time remap. length = output duration as a multiple of the trimmed clip. */
data class Remap(val keys: List<Key>, val length: Float) {
    fun segment(t: Float) = keys.indexOfLast { it.t <= t }.coerceIn(0, keys.size - 2)

    fun valueAt(t: Float): Float {
        val i = segment(t)
        val a = keys[i]
        val b = keys[i + 1]
        val p = ((t - a.t) / (b.t - a.t)).coerceIn(0f, 1f)
        return (a.v + (b.v - a.v) * a.ease.at(p)).coerceIn(0f, 1f)
    }

    /** Source time in seconds for every output frame. */
    fun timeMap(clip: Double, seconds: Double, fps: Int): DoubleArray {
        val n = maxOf(2, Math.round(seconds * fps).toInt())
        return DoubleArray(n) { valueAt(it.toFloat() / (n - 1)) * clip }
    }

    /** Average playback speed of segment i (1 = normal). */
    fun speed(i: Int): Float {
        val a = keys[i]
        val b = keys[i + 1]
        return kotlin.math.abs(b.v - a.v) / ((b.t - a.t) * length)
    }

    /** Like After Effects: keyframes closer together play faster. Other segments keep their timing. */
    fun withSpeed(i: Int, speed: Float): Remap {
        val travel = kotlin.math.abs(keys[i + 1].v - keys[i].v)
        if (travel < 0.001f) return this // a freeze has no speed
        val lengths = FloatArray(keys.size - 1) { (keys[it + 1].t - keys[it].t) * length }
        lengths[i] = travel / speed.coerceIn(MIN_SPEED, MAX_SPEED)
        val total = lengths.sum()
        var at = 0f
        val moved = keys.mapIndexed { n, k ->
            val t = if (n == keys.size - 1) 1f else at / total
            if (n < lengths.size) at += lengths[n]
            k.copy(t = t)
        }
        return Remap(moved, total)
    }

    fun encode() = "$length;" + keys.joinToString(";") {
        "${it.t},${it.v},${it.ease.x1},${it.ease.y1},${it.ease.x2},${it.ease.y2}"
    }

    companion object {
        fun decode(s: String): Remap {
            val parts = s.split(";")
            return Remap(parts.drop(1).map {
                val n = it.split(",").map(String::toFloat)
                Key(n[0], n[1], Ease(n[2], n[3], n[4], n[5]))
            }, parts[0].toFloat())
        }

        const val MIN_SPEED = 0.05f
        const val MAX_SPEED = 16f

        private fun line(speed: Float) = Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 1 / speed)

        /**
         * Builds a remap from a speed curve: pairs of (position in clip, speed there).
         * Bezier handles are set so the speed is continuous through every keyframe.
         */
        fun fromSpeeds(vararg points: Pair<Float, Float>): Remap {
            val times = FloatArray(points.size)
            for (i in 1 until points.size) {
                val dv = points[i].first - points[i - 1].first
                times[i] = times[i - 1] + 2 * dv / (points[i].second + points[i - 1].second)
            }
            val total = times.last()
            return Remap(points.indices.map { i ->
                val ease = if (i == points.size - 1) Ease.LINEAR else {
                    val s0 = points[i].second
                    val s1 = points[i + 1].second
                    Ease(1f / 3, 2f / 3 * s0 / (s0 + s1), 2f / 3, 1 - 2f / 3 * s1 / (s0 + s1))
                }
                Key(if (i == points.size - 1) 1f else times[i] / total, points[i].first, ease)
            }, total)
        }

        // CapCut's six curve names, rebuilt from their described speed patterns
        val PRESETS: LinkedHashMap<String, Remap> = linkedMapOf(
            // traced from an After Effects tutorial: fast launch, round top, fast return
            "Microwave" to Remap(listOf(
                Key(0f, 0f, Ease(0f, 0.75f, 0.67f, 1f)), Key(0.5f, 1f, Ease(0.33f, 0f, 0.95f, 0.25f)), Key(1f, 0f)), 4f),
            "Start and end" to Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 1f),
            "Montage" to fromSpeeds(0f to 0.6f, 0.2f to 3f, 0.4f to 0.4f, 0.6f to 3f, 0.8f to 0.4f, 1f to 1.5f),
            "Hero" to fromSpeeds(0f to 1.5f, 0.3f to 3f, 0.5f to 0.25f, 0.7f to 3f, 1f to 1.5f),
            "Bullet" to fromSpeeds(0f to 4f, 0.35f to 4f, 0.45f to 0.15f, 0.55f to 0.15f, 0.65f to 4f, 1f to 4f),
            "Jump Cut" to fromSpeeds(0f to 1f, 0.3f to 1f, 0.4f to 5f, 0.5f to 0.5f, 0.6f to 0.5f, 0.7f to 5f, 0.8f to 1f, 1f to 1f),
            "Flash In" to fromSpeeds(0f to 5f, 0.3f to 4f, 0.55f to 1f, 1f to 0.7f),
            "Flash Out" to fromSpeeds(0f to 0.7f, 0.45f to 1f, 0.7f to 4f, 1f to 5f),
            "Smooth 75%" to line(0.75f),
            "Smooth 50%" to line(0.5f),
            "Smooth 25%" to line(0.25f),
            "Smooth 10%" to line(0.1f),
            "Reverse" to Remap(listOf(Key(0f, 1f, Ease.LINEAR), Key(1f, 0f, Ease.LINEAR)), 1f),
        )
    }
}
