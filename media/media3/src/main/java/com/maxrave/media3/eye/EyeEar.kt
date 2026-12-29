package com.maxrave.media3.eye

import com.maxrave.media3.audio.Fft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// MZKXLF-HOOK: no borrar en merge - el ojo del nubia baila con la musica
/**
 * Lo que el ojo oye de una cancion: cuanto pegan los bajos y los agudos, y que nota canta la voz.
 * No usa nada de Android, asi que se puede probar con archivos de audio.
 *
 * La voz sale de tres pasos: casi siempre esta en el centro, asi que se le resta lo que suena a los
 * lados; luego se busca la nota cuyos armonicos suman mas; y al final se escoge el camino de notas
 * mas probable, porque una voz se mueve poquito a poco.
 */
internal class EyeEar(
    rate: Int,
    /** Microsegundo de la cancion donde empezo a oir. */
    val startUs: Long,
    /** Otro pedazo de la misma cancion, si se salto a otra parte: lo que ya aprendio sirve. */
    before: EyeEar? = null,
) {
    // ---- Fuerza cada 10 ms ----
    private val hop = max(1, rate / 100)
    private val hopUs = hop * 1_000_000.0 / rate
    val bass = Ring(RING)
    val treble = Ring(RING)

    /** Lo que suena al frente en el rango de la voz: sirve para saber en que momento exacto entra. */
    val front = Ring(RING)
    private var sumLow = 0.0
    private var sumHigh = 0.0
    private var sumAll = 0.0
    private var sumMid = 0.0
    private var sumSide = 0.0
    private var inHop = 0
    private var fewInHop = 0

    /** Lo fuerte que ha sonado la cancion hasta ahora: sube rapido y baja muy despacio. */
    var loudest: Float = before?.loudest ?: 0.16f
        private set
    private var slow = 0f

    /** Lo fuerte que suena ahora comparado con lo mas fuerte: 1 en un coro, menos en una estrofa. */
    val level = Ring(RING)

    // ---- La voz cada 20 ms ----
    private val divide = max(1, Math.round(rate / 12_000f))
    private val voiceRate = rate.toDouble() / divide
    private val taps = 16 * divide
    private val fir =
        DoubleArray(taps).also { h ->
            val cut = 0.4275 / divide
            for (i in h.indices) {
                val x = i - (taps - 1) / 2.0
                val sinc = if (abs(x) < 1e-9) 2 * cut else sin(2 * PI * cut * x) / (PI * x)
                h[i] = sinc * (0.54 - 0.46 * cos(2 * PI * i / (taps - 1)))
            }
            val total = h.sum()
            for (i in h.indices) h[i] /= total
        }
    // Cada muestra se guarda dos veces: asi las ultimas siempre estan seguidas.
    private val lastMid = DoubleArray(taps * 2)
    private val lastSide = DoubleArray(taps * 2)
    private var writeAt = 0
    private var untilNext = divide

    // Los agudos necesitan todas las muestras. Lo demas se oye igual con una de cada cuatro, y gasta mucho menos.
    private val high = Filter(Biquad.sections(FOURTH, 2500.0, rate.toDouble(), high = true))
    private val low = Filter(Biquad.sections(FOURTH, 150.0, voiceRate, high = false))
    private val midBand = Filter(Biquad.sections(SECOND, 250.0, voiceRate, high = true) + Biquad.sections(SECOND, 3500.0, voiceRate, high = false))
    private val sideBand = Filter(Biquad.sections(SECOND, 250.0, voiceRate, high = true) + Biquad.sections(SECOND, 3500.0, voiceRate, high = false))
    private val mids = DoubleArray(SIZE)
    private val sides = DoubleArray(SIZE)
    private var filled = 0L
    private var frame = 0L
    private val step = voiceRate / FRAMES_PER_SECOND
    private val window = DoubleArray(SIZE) { 0.5 - 0.5 * cos(2 * PI * it / SIZE) }
    private val fft = Fft(SIZE)
    private val re = DoubleArray(SIZE)
    private val im = DoubleArray(SIZE)
    private val centre = DoubleArray(SIZE / 2 + 1)
    private val squeezed = DoubleArray(SIZE / 2 + 1)

    // Donde cae cada armonico de cada nota, y el punto medio entre uno y otro, ya calculados.
    private val places = IntArray(NOTES * HARMONICS * 2)
    private val rests = DoubleArray(places.size)
    private val weights = DoubleArray(places.size)

    init {
        for (n in 0 until NOTES) {
            for (h in 0 until HARMONICS) {
                for (half in 0..1) {
                    val at = hertz(n) * (h + 1 - half * .5) / voiceRate * SIZE
                    val i = (n * HARMONICS + h) * 2 + half
                    if (hertz(n) * (h + 1) / voiceRate * SIZE >= SIZE / 2 - 1) continue
                    places[i] = at.toInt()
                    rests[i] = at - at.toInt()
                    weights[i] = WEIGHT[h] * if (half == 0) 1.0 else -.5
                }
            }
        }
    }
    private val salience = DoubleArray(NOTES)
    private var score = DoubleArray(NOTES)
    private var next = DoubleArray(NOTES)
    private var silent = CALM
    private val from = Array(BACK) { ShortArray(NOTES + 1) }

    /** Nota de la voz: 0 es 130 Hz y cada paso es un cuarto de semitono; -1 si nadie canta. */
    val note = Ring(RING / 2)

    /** Fuerza de la voz, suma de sus armonicos. */
    val sing = Ring(RING / 2)
    private val spectra = Array(BACK) { FloatArray(SIZE / 2 + 1) }

    val hops: Long get() = level.size
    val frames: Long get() = note.size

    fun hopUs(k: Long): Long = startUs + ((k + .5) * hopUs).toLong()

    fun frameUs(k: Long): Long = startUs + ((k * step + SIZE / 2) / voiceRate * 1_000_000).toLong()

    fun hopAt(us: Long): Long = ((us - startUs) / hopUs - .5).toLong()

    fun frameAt(us: Long): Long = (((us - startUs) / 1_000_000.0 * voiceRate - SIZE / 2) / step).toLong()

    /** Hasta donde ya se oyo todo, voz incluida. */
    val heardUs: Long get() = if (frames == 0L) startUs else frameUs(frames - 1)

    /** Audio nuevo: izquierda, derecha, izquierda, derecha... */
    fun add(pairs: FloatArray) {
        var i = 0
        while (i + 1 < pairs.size) {
            val left = pairs[i]
            val right = pairs[i + 1]
            i += 2
            val mid = (left + right) * .5
            val side = (left - right) * .5
            val h = high.next(mid)
            sumHigh += h * h
            sumAll += mid * mid
            lastMid[writeAt] = mid
            lastMid[writeAt + taps] = mid
            lastSide[writeAt] = side
            lastSide[writeAt + taps] = side
            if (++writeAt == taps) writeAt = 0
            if (--untilNext == 0) {
                untilNext = divide
                reduce()
            }
            if (++inHop == hop) endHop()
        }
    }

    private fun endHop() {
        val few = max(1, fewInHop)
        bass.add(sqrt(sumLow / few + 1e-9).toFloat())
        treble.add(sqrt(sumHigh / hop + 1e-9).toFloat())
        front.add(max(0.0, sqrt(sumMid / few) - 1.2 * sqrt(sumSide / few)).toFloat())
        val now = sqrt(sumAll / hop + 1e-9).toFloat()
        slow += (now - slow) * if (level.size < 60) .05f else .006f
        loudest = if (slow > loudest) loudest + (slow - loudest) * .01f else loudest - (loudest - slow) * .00012f
        level.add(slow / loudest)
        sumLow = 0.0
        sumHigh = 0.0
        sumAll = 0.0
        sumMid = 0.0
        sumSide = 0.0
        inHop = 0
        fewInHop = 0
    }

    /** Una de cada [divide] muestras, sin que lo agudo se disfrace de grave. */
    private fun reduce() {
        var m = 0.0
        var s = 0.0
        val end = writeAt + taps - 1
        for (i in 0 until taps / 2) {
            m += (lastMid[writeAt + i] + lastMid[end - i]) * fir[i]
            s += (lastSide[writeAt + i] + lastSide[end - i]) * fir[i]
        }
        val l = low.next(m)
        val a = midBand.next(m)
        val b = sideBand.next(s)
        sumLow += l * l
        sumMid += a * a
        sumSide += b * b
        fewInHop++
        val at = (filled % SIZE).toInt()
        mids[at] = m
        sides[at] = s
        filled++
        if (filled >= (frame * step).toLong() + SIZE) {
            listen()
            frame++
        }
    }

    private fun listen() {
        // Dos cuentas en una: el centro va en la parte real y los lados en la imaginaria.
        for (i in 0 until SIZE) {
            val j = ((filled + i) and (SIZE - 1L)).toInt()
            re[i] = mids[j] * window[i]
            im[i] = sides[j] * window[i]
        }
        fft.forward(re, im)
        val keep = spectra[(frame % BACK).toInt()]
        for (k in 0..SIZE / 2) {
            val o = (SIZE - k) % SIZE
            val mid = length(re[k] + re[o], im[k] - im[o]) / 2
            val side = length(im[k] + im[o], re[o] - re[k]) / 2
            centre[k] = max(0.0, mid - 1.2 * side)
            squeezed[k] = centre[k].pow(.6)
            keep[k] = centre[k].toFloat()
        }
        var energy = 0.0
        for (k in (120 / voiceRate * SIZE).toInt() until min(SIZE / 2, (4500 / voiceRate * SIZE).toInt())) energy += squeezed[k] * squeezed[k]
        val scale = if (energy > 1e-3) 1 / sqrt(energy) else 0.0
        for (n in 0 until NOTES) {
            var s = 0.0
            for (i in n * HARMONICS * 2 until (n + 1) * HARMONICS * 2) {
                val p = places[i]
                val here = squeezed[p]
                s += weights[i] * (here + (squeezed[p + 1] - here) * rests[i])
            }
            salience[n] = max(0.0, s) * scale
        }
        follow()
        sing.add(0f)
        note.add(-1f)
    }

    private fun length(
        x: Double,
        y: Double,
    ): Double = sqrt(x * x + y * y)

    /** Lo que cuesta moverse tantos cuartos de semitono de una lectura a la otra. */
    private val leap = DoubleArray((JUMP_MAX / JUMP * PER_SEMITONE).toInt() + 1) { JUMP * it / PER_SEMITONE }

    /** El camino mas probable: seguir en la misma nota no cuesta, moverse un poquito cuesta poco, y callarse tambien es una opcion. */
    private fun follow() {
        val back = from[(frame % BACK).toInt()]
        var top = 0
        for (n in 1 until NOTES) if (score[n] > score[top]) top = n
        val best = score[top]
        val reach = leap.size - 1
        for (n in 0 until NOTES) {
            var value = best - JUMP_MAX
            var who = top
            for (o in max(0, n - reach)..min(NOTES - 1, n + reach)) {
                val v = score[o] - leap[abs(n - o)]
                if (v > value) {
                    value = v
                    who = o
                }
            }
            if (silent - CHANGE > value) {
                value = silent - CHANGE
                who = -1
            }
            next[n] = value + salience[n]
            back[n] = who.toShort()
        }
        val stays = silent >= best - CHANGE
        back[NOTES] = if (stays) -1 else top.toShort()
        silent = max(silent, best - CHANGE) + CALM
        val floor = max(silent, next.max())
        for (n in 0 until NOTES) next[n] -= floor
        silent -= floor
        score = next.also { next = score }
    }

    /** Vuelve a leer las notas de los ultimos 2 segundos: con lo que vino despues se corrigen solas. */
    fun settle() {
        if (frames == 0L) return
        var now = -1
        for (n in 0 until NOTES) if (score[n] > (if (now < 0) silent else score[now])) now = n
        var k = frames - 1
        val until = max(0L, frames - BACK + 1)
        while (k >= until) {
            note[k] = now.toFloat()
            val seen = spectra[(k % BACK).toInt()]
            var energy = 0.0
            if (now >= 0) {
                for (h in 0 until HARMONICS) {
                    val b = Math.round(hertz(now) * (h + 1) / voiceRate * SIZE).toInt()
                    if (b <= SIZE / 2) energy += seen[b] * seen[b].toDouble()
                }
            }
            sing[k] = sqrt(energy).toFloat()
            now = from[(k % BACK).toInt()][if (now < 0) NOTES else now].toInt()
            k--
        }
    }

    companion object {
        /** 40 segundos de fuerza y de voz. */
        const val RING = 4096
        const val FRAMES_PER_SECOND = 50
        const val PER_SEMITONE = 4
        const val NOTES = 144
        private const val SIZE = 1024
        private const val HARMONICS = 8
        private const val BACK = 100
        private const val JUMP = .06
        private const val JUMP_MAX = .4
        private const val CALM = .45
        private const val CHANGE = .5

        /** Butterworth de orden 4 y de orden 2. */
        private val FOURTH = doubleArrayOf(0.541196100146197, 1.306562964876377)
        private val SECOND = doubleArrayOf(0.707106781186548)
        private val WEIGHT = DoubleArray(HARMONICS) { .84.pow(it) }

        fun hertz(note: Int): Double = 130.0 * 2.0.pow(note / 12.0 / PER_SEMITONE)

        fun decibels(v: Float): Float = 20 * log10(v + 1e-6f)
    }
}

/** Los ultimos [room] valores de algo que no para de crecer. */
internal class Ring(
    private val room: Int,
) {
    private val data = FloatArray(room)
    var size = 0L
        private set

    val oldest: Long get() = max(0L, size - room)

    fun add(v: Float) {
        data[(size++ % room).toInt()] = v
    }

    operator fun get(k: Long): Float = if (k < oldest || k >= size) 0f else data[(k % room).toInt()]

    operator fun set(
        k: Long,
        v: Float,
    ) {
        if (k in oldest until size) data[(k % room).toInt()] = v
    }
}

/** Varios filtros de orden 2, uno detras de otro. */
internal class Filter(
    private val sections: Array<Biquad>,
) {
    fun next(x: Double): Double {
        var v = x
        for (s in sections) v = s.next(v)
        return v
    }
}

internal class Biquad(
    private val b0: Double,
    private val b1: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun next(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b0 * x - a2 * y
        return y
    }

    companion object {
        /** Un Butterworth: una seccion por cada valor de [qs]. */
        fun sections(
            qs: DoubleArray,
            cut: Double,
            rate: Double,
            high: Boolean,
        ): Array<Biquad> {
            val k = tan(PI * min(cut, rate * .45) / rate)
            return Array(qs.size) {
                val n = 1 / (1 + k / qs[it] + k * k)
                val g = (if (high) 1.0 else k * k) * n
                Biquad(g, if (high) -2 * g else 2 * g, 2 * (k * k - 1) * n, (1 - k / qs[it] + k * k) * n)
            }
        }
    }
}

/** Suaviza como una campana de ancho [sigma], repitiendo las orillas. */
internal fun smooth(
    x: FloatArray,
    sigma: Double,
): FloatArray {
    val r = (4 * sigma + .5).toInt()
    val w = DoubleArray(2 * r + 1) { exp(-.5 * ((it - r) / sigma).pow(2)) }
    val total = w.sum()
    for (i in w.indices) w[i] /= total
    return FloatArray(x.size) { i ->
        var s = 0.0
        if (i >= r && i + r < x.size) {
            for (j in w.indices) s += x[i - r + j] * w[j]
            return@FloatArray s.toFloat()
        }
        for (j in -r..r) {
            var k = i + j
            while (k < 0 || k >= x.size) k = if (k < 0) -k - 1 else 2 * x.size - k - 1
            s += x[k] * w[j + r]
        }
        s.toFloat()
    }
}

/** El valor que supera al [p] por ciento de los demas. */
internal fun percentile(
    x: FloatArray,
    p: Double,
): Float {
    if (x.isEmpty()) return 0f
    val s = x.sortedArray()
    val at = p / 100 * (s.size - 1)
    val i = at.toInt()
    return if (i + 1 < s.size) (s[i] + (s[i + 1] - s[i]) * (at - i)).toFloat() else s[i]
}
