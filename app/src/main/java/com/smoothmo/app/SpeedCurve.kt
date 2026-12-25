package com.smoothmo.app

import kotlin.math.exp
import kotlin.math.ln

/** A speed keyframe. x = position in the selected clip (0..1), speed = playback speed (1 = normal). */
data class Key(val x: Float, val speed: Float)

class SpeedCurve(keys: List<Key>) {
    val keys: List<Key> = keys
        .map { Key(it.x.coerceIn(0f, 1f), it.speed.coerceIn(MIN, MAX)) }
        .sortedBy { it.x }

    init { require(this.keys.isNotEmpty()) }

    /** Eased between keys, in log space so 0.25x -> 1x -> 4x feels even. */
    fun speedAt(x: Float): Float {
        if (x <= keys.first().x) return keys.first().speed
        if (x >= keys.last().x) return keys.last().speed
        val i = keys.indexOfLast { it.x <= x }
        val a = keys[i]
        val b = keys[i + 1]
        val t = (x - a.x) / (b.x - a.x)
        val e = t * t * (3 - 2 * t)
        return exp(ln(a.speed) * (1 - e) + ln(b.speed) * e)
    }

    /** Source time (seconds from clip start) for every output frame. */
    fun timeMap(duration: Double, fps: Int): DoubleArray {
        val out = ArrayList<Double>()
        var s = 0.0
        val dt = 1.0 / fps
        while (s < duration) {
            out.add(s)
            val v = speedAt((s / duration).toFloat()).toDouble()
            // midpoint step keeps fast ramps accurate
            val mid = ((s + v * dt / 2) / duration).toFloat()
            s += speedAt(mid) * dt
        }
        return out.toDoubleArray()
    }

    /** Move the middle of the curve so the effect lands on the chosen moment. */
    fun centeredAt(moment: Float): SpeedCurve {
        val shift = moment - 0.5f
        val moved = keys.map { Key(it.x + shift, it.speed) }
            .filter { it.x > 0f && it.x < 1f }
        val old = SpeedCurve(keys)
        return SpeedCurve(
            listOf(Key(0f, old.speedAt(-shift))) + moved + Key(1f, old.speedAt(1f - shift))
        )
    }

    fun encode() = keys.joinToString(";") { "${it.x},${it.speed}" }

    companion object {
        const val MIN = 0.125f
        const val MAX = 4f

        fun decode(s: String) = SpeedCurve(s.split(";").map {
            val (x, v) = it.split(",")
            Key(x.toFloat(), v.toFloat())
        })

        private fun c(vararg p: Pair<Float, Float>) = SpeedCurve(p.map { Key(it.first, it.second) })

        val PRESETS: LinkedHashMap<String, SpeedCurve> = linkedMapOf(
            "Velocity Edit" to c(0f to 2.5f, 0.3f to 2.5f, 0.5f to 0.25f, 0.7f to 2.5f, 1f to 2.5f),
            "Smooth 4x" to c(0f to 0.25f, 1f to 0.25f),
            "Beat Drop" to c(0f to 1f, 0.45f to 1.5f, 0.5f to 0.2f, 0.75f to 0.3f, 1f to 1f),
            "Hero Moment" to c(0f to 1f, 0.3f to 1f, 0.5f to 0.25f, 1f to 0.25f),
            "Flash Ramp" to c(0f to 1f, 0.2f to 4f, 0.35f to 0.5f, 0.5f to 4f, 0.65f to 0.5f, 0.8f to 4f, 1f to 1f),
        )
    }
}
