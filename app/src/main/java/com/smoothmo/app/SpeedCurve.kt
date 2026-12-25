package com.smoothmo.app

import kotlin.math.exp
import kotlin.math.ln

/** A speed keyframe. x = position in the selected clip (0..1), speed = playback speed (1 = normal). */
data class Key(val x: Float, val speed: Float)

/** Which way the clip plays. */
enum class Motion(val label: String) {
    FORWARD("Forward"), REVERSE("Reverse"), BOOMERANG("Boomerang"), MICROWAVE("Microwave");

    /** Legs of the trip through the clip, as fractions of its length. */
    fun legs(): List<Pair<Double, Double>> {
        val stops = when (this) {
            FORWARD -> listOf(0.0, 1.0)
            REVERSE -> listOf(1.0, 0.0)
            BOOMERANG -> listOf(0.0, 1.0, 0.0)
            MICROWAVE -> listOf(0.0, 1.0, 0.0) // timed by microwaveMap
        }
        return stops.zipWithNext()
    }
}

class SpeedCurve(keys: List<Key>, val motion: Motion = Motion.FORWARD) {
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
        val dt = 1.0 / fps
        for ((from, to) in motion.legs()) {
            val length = kotlin.math.abs(to - from) * duration
            val dir = if (to > from) 1.0 else -1.0
            var done = 0.0
            while (done < length - 1e-9) {
                val s = from * duration + dir * done
                out.add(s.coerceIn(0.0, duration))
                val v = speedAt((s / duration).toFloat()).toDouble()
                done += v * dt
            }
        }
        return out.toDoubleArray()
    }

    /**
     * Three keyframes on the value graph: start, peak (on the off-beat), start (next beat).
     * Fast off each beat, nearly still at the peak.
     */
    fun microwaveMap(length: Double, fps: Int, bpm: Int, loops: Int): DoubleArray {
        val perBeat = maxOf(4, Math.round(60.0 / bpm * fps).toInt())
        return DoubleArray(perBeat * loops) { i ->
            val u = (i % perBeat).toDouble() / perBeat
            val value = if (u < 0.5) {
                val r = 1 - u * 2
                1 - r * r * r
            } else {
                val a = (u - 0.5) * 2
                1 - a * a * a
            }
            value * length
        }
    }

    fun with(m: Motion) = SpeedCurve(keys, m)

    /** Move the middle of the curve so the effect lands on the chosen moment. */
    fun centeredAt(moment: Float): SpeedCurve {
        val shift = moment - 0.5f
        val moved = keys.map { Key(it.x + shift, it.speed) }
            .filter { it.x > 0f && it.x < 1f }
        val old = this
        return SpeedCurve(
            listOf(Key(0f, old.speedAt(-shift))) + moved + Key(1f, old.speedAt(1f - shift)),
            motion
        )
    }

    fun encode() = motion.name + "|" + keys.joinToString(";") { "${it.x},${it.speed}" }

    companion object {
        const val MIN = 0.1f
        const val MAX = 4f

        fun decode(s: String): SpeedCurve {
            // presets saved by the first version have no direction
            val motion = if ('|' in s) Motion.valueOf(s.substringBefore('|')) else Motion.FORWARD
            return SpeedCurve(s.substringAfter('|').split(";").map {
                val (x, v) = it.split(",")
                Key(x.toFloat(), v.toFloat())
            }, motion)
        }

        fun flat(speed: Float) = SpeedCurve(listOf(Key(0f, speed), Key(1f, speed)))

        private fun c(vararg p: Pair<Float, Float>) = SpeedCurve(p.map { Key(it.first, it.second) })

        val PRESETS: LinkedHashMap<String, SpeedCurve> = linkedMapOf(
            "Velocity Edit" to c(0f to 2.5f, 0.3f to 2.5f, 0.5f to 0.25f, 0.7f to 2.5f, 1f to 2.5f),
            "Microwave" to flat(1f).with(Motion.MICROWAVE),
            "Fast Remap" to c(0f to 3.5f, 0.2f to 3.5f, 0.32f to 0.4f, 0.45f to 3.5f, 0.65f to 3.5f, 0.78f to 0.3f, 1f to 0.3f),
            "Smooth 75%" to flat(0.75f),
            "Smooth 50%" to flat(0.5f),
            "Smooth 25%" to flat(0.25f),
            "Smooth 10%" to flat(0.1f),
            "Beat Drop" to c(0f to 1f, 0.45f to 1.5f, 0.5f to 0.2f, 0.75f to 0.3f, 1f to 1f),
            "Hero Moment" to c(0f to 1f, 0.3f to 1f, 0.5f to 0.25f, 1f to 0.25f),
            "Flash Ramp" to c(0f to 1f, 0.2f to 4f, 0.35f to 0.5f, 0.5f to 4f, 0.65f to 0.5f, 0.8f to 4f, 1f to 1f),
        )
    }
}
