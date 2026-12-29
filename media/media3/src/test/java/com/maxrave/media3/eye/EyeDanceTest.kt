package com.maxrave.media3.eye

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class EyeDanceTest {
    private val rate = 44_100

    /** Toca [seconds] de una señal como lo hace el reproductor: 1.7 s adelante de lo que se oye. */
    private fun dance(
        seconds: Double,
        sound: (Double) -> Pair<Double, Double>,
    ): List<EyeStep> {
        val ear = EyeEar(rate, 0)
        val dance = EyeDance(ear)
        val steps = ArrayList<EyeStep>()
        val part = rate / 20
        for (n in 0 until (seconds * 20).toInt()) {
            ear.add(
                FloatArray(part * 2).also {
                    for (i in 0 until part) {
                        val (left, right) = sound((n * part + i).toDouble() / rate)
                        it[i * 2] = left.toFloat()
                        it[i * 2 + 1] = right.toFloat()
                    }
                },
            )
            val now = (n + 1) * 50_000L - 1_700_000L
            if (now >= 0) steps += dance.plan(now)
        }
        return steps
    }

    private fun drum(t: Double): Double {
        val since = t % .5
        return .7 * exp(-since * 18) * sin(2 * PI * 62 * since)
    }

    /** Una voz de mentira: una nota con sus armonicos. */
    private fun sing(
        t: Double,
        hertz: Double,
    ): Double = (1..8).sumOf { sin(2 * PI * hertz * it * t) / it } * .16

    private fun flashes(steps: List<EyeStep>): List<Long> {
        val found = ArrayList<Long>()
        var edge = 0f
        var up = false
        for (s in steps) {
            val shine = EyeColors.shine(s.color, s.level)
            if (up) {
                edge = maxOf(edge, shine)
                if (edge - shine >= .1f) {
                    up = false
                    edge = shine
                }
            } else {
                edge = minOf(edge, shine)
                if (shine - edge >= .1f) {
                    found.add(s.us)
                    up = true
                    edge = shine
                }
            }
        }
        return found
    }

    @Test
    fun everyDrumLightsUpOnTime() {
        val hits = dance(9.0) { t -> drum(t).let { it to it } }.filter { it.why == EyeStep.Why.HIT }
        for (beat in 1..12) {
            val us = beat * 500_000L
            assertTrue("no light for the beat at $us", hits.any { abs(it.us - us) < 40_000 })
        }
    }

    @Test
    fun higherNotesAreLighter() {
        // Un segundo grave, un segundo agudo. Los primeros sirven para que aprenda el rango de la voz.
        val steps = dance(14.0) { t -> sing(t, if (t.toInt() % 2 == 0) 220.0 else 440.0).let { it to it } }

        fun shineAt(us: Long) = steps.last { it.us <= us }.let { EyeColors.shine(it.color, it.level) }
        for (second in 4..9 step 2) {
            val low = shineAt(second * 1_000_000L + 700_000)
            val high = shineAt(second * 1_000_000L + 1_700_000)
            assertTrue("second $second: low $low, high $high", low > 0 && high > low * 1.5f)
        }
    }

    @Test
    fun neverMoreThanThreeFlashesInASecond() {
        val random = Random(7)
        val noise = DoubleArray(rate) { random.nextDouble(-1.0, 1.0) }
        val steps =
            dance(16.0) { t ->
                val on = (t * 7) % 1.0 < .5
                val note = sing(t, 200.0 + 90 * ((t * 7).toInt() * 5 % 7))
                val x = if (on) .5 * noise[(t * rate).toInt() % rate] + note else 0.0
                x to x * .8
            }
        assertTrue(steps.isNotEmpty())
        val found = flashes(steps)
        for (i in 3 until found.size) assertTrue("four flashes within a second at ${found[i]}", found[i] - found[i - 3] >= 1_000_000)
    }

    @Test
    fun silenceStaysDark() = assertEquals(0, dance(5.0) { 0.0 to 0.0 }.size)

    @Test
    fun theColourListFitsTheService() {
        // MyOS usa 0x201 y 0x301 para otra cosa.
        assertTrue(EyeColors.table.size + 16 < 0x201)
        assertEquals(EyeColors.table.size % EyeColors.LEVELS.size, 0)
    }

    @Test
    fun theClockFollowsPausesAndJumps() {
        val clock = EyeClock()
        var now = 0L

        fun play(
            fromMs: Long,
            marks: Int,
        ) = repeat(marks) { i ->
            now += 50_000_000
            clock.mark("a", fromMs + i * 50L - i % 3 * 4, true, 1f, now)
        }
        assertNull(clock.at(now))
        play(1_000, 30)
        assertEquals(1_000_000.0 + 29 * 50_000, clock.at(now)!!.toDouble(), 6_000.0)
        play(60_000, 4)
        assertEquals(60_000_000.0 + 3 * 50_000, clock.at(now)!!.toDouble(), 10_000.0)
        clock.mark("a", 61_000, false, 1f, now)
        assertNull(clock.at(now))
        play(61_000, 3)
        assertNotNull(clock.at(now))
        assertNull(clock.at(now + 2_000_000_000))
    }
}
