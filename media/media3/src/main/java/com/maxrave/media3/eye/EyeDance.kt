package com.maxrave.media3.eye

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

// MZKXLF-HOOK: no borrar en merge - el ojo del nubia baila con la musica
/** Una orden para la luz: en que momento de la cancion, que color de [EyeColors] y con cuanta fuerza. */
internal class EyeStep(
    val us: Long,
    val color: Int,
    /** Lugar en [EyeColors.LEVELS]; -1 es apagada. */
    val level: Int,
    val why: Why,
) {
    enum class Why { HIT, VOICE_HIT, ACCENT, VOICE, FALL }
}

/**
 * Decide que hace la luz con lo que oye [EyeEar].
 *
 * El golpe pone el cuando y la voz pone el color. Cada golpe del bajo y la bateria prende la luz y
 * la deja caer. Mientras alguien canta, la luz no se apaga: su color sube y baja con la nota, de
 * oscuro a claro, y brilla mas cuanto mas fuerte y agudo canta. Si la voz pega como un golpe, es un golpe.
 */
internal class EyeDance(
    private val ear: EyeEar,
    before: EyeDance? = null,
) {
    private class Hit(
        val us: Long,
        val strength: Float,
        val bass: Float,
        val voice: Boolean,
        /** Un golpecito de la voz entre dos golpes de verdad. */
        val accent: Boolean = false,
    )

    // Hasta donde ya esta decidido, y como quedo la luz.
    private var doneHop = -1L
    private var lastHitUs = Long.MIN_VALUE / 4
    private val struck = ArrayDeque<Long>()
    private var lastStepUs = Long.MIN_VALUE / 4
    private var color = 0
    private var level = -1

    // Los destellos del ultimo segundo, contados por la luz que de verdad se ve.
    private val flashes = ArrayDeque<Long>()
    private var rising = false
    private var turning = 0f

    // El golpe que sigue sonando.
    private var hit: Hit? = null
    private var hitPower = 0f
    private var hitColor = 0
    private var hitLoud = false

    // Los colores: cambian de familia con cada frase, o cada tantos compases si nadie canta.
    private var family: Int = before?.family ?: 0
    private var familyUs = Long.MIN_VALUE / 4
    private var loud = false

    // La voz.
    private var singing = false
    private var held = 0f
    private var around = 0f
    private var voicePower = 0f
    private var voiceColor = 0
    private var voiceEndUs = Long.MIN_VALUE / 4
    private var frame = -1L
    private val heardNotes: DoubleArray = before?.heardNotes?.copyOf() ?: DoubleArray(EyeEar.NOTES)
    private var counted = 0L
    private var weight: Double = before?.weight ?: 1.0
    private var voiceTop: Float = before?.voiceTop ?: 1e-3f

    /** Las ordenes nuevas, en orden. [nowUs] es lo que se esta oyendo ahora. */
    fun plan(nowUs: Long): List<EyeStep> {
        val until = min(nowUs + AHEAD_US, ear.heardUs - min(MARGIN_US, (ear.heardUs - nowUs) / 2))
        val nowHop = ear.hopAt(nowUs)
        if (doneHop < nowHop - 5) {
            // Recien empieza o se quedo atras: lo que ya paso no se manda.
            doneHop = max(0, nowHop)
            lastHitUs = max(lastHitUs, nowUs - APART_US)
        }
        val last = min(ear.hopAt(until), ear.hops - 1)
        // Con bastante camino por delante se decide de a mas, y asi el celular descansa.
        if (last - doneHop < if (last - nowHop > 60) 25 else 15) return emptyList()
        ear.settle()
        count()
        val hits = choose()
        val steps = ArrayList<EyeStep>()
        var next = 0
        var h = doneHop + 1
        while (h <= last) {
            val us = ear.hopUs(h)
            listen(us)
            while (next < hits.size && hits[next].us < us - 5_000) next++
            val hit = hits.getOrNull(next)?.takeIf { it.us <= us + 5_000 }
            if (hit != null) {
                next++
                strike(hit, us, steps)
            } else {
                rest(us, (hits.getOrNull(next)?.us ?: Long.MAX_VALUE) - us, steps)
            }
            h++
        }
        doneHop = last
        return steps
    }

    private fun strike(
        now: Hit,
        us: Long,
        steps: MutableList<EyeStep>,
    ) {
        // El golpe trae la nota que entra, no la que se va.
        if (singing) entering(us)
        struck.addLast(us)
        while (struck.first() < us - 1_500_000) struck.removeFirst()
        if (now.accent) {
            if (!singing && !soon(us)) return
            hit = now
            hitPower = min(1f, voicePower + .22f)
            hitColor = voiceColor
            emit(us, hitColor, hitPower, EyeStep.Why.ACCENT, steps)
            return
        }
        val volume = volume(us)
        val since = us - familyUs
        // Cuando entra o termina un coro los colores cambian con el primer golpe fuerte, cante quien cante.
        val turn = if (loud) volume < .72f else volume > .9f
        if (since > 2_600_000 && now.bass > .55f && (turn || !singing) || !singing && since > 5_200_000) change(us)
        val base = .7f + .3f * ((volume - .6f) / .3f).coerceIn(0f, 1f)
        hitPower = base * min(1f, .72f + .4f * min(1f, now.strength))
        if (now.voice) hitPower = max(hitPower, .8f + .2f * now.strength)
        if (singing) hitPower = max(hitPower, voicePower + .25f)
        hitPower = min(1f, hitPower)
        // A media frase la voz toma aire: el golpe sigue con sus colores.
        val phrase = singing || us - voiceEndUs < 300_000 || soon(us)
        hitColor =
            when {
                phrase -> voiceColor
                now.bass > .62f -> palette()[0]
                now.bass < .35f -> palette()[1]
                else -> palette()[2]
            }
        hit = now
        hitLoud = loud
        lastHitUs = us
        emit(us, hitColor, hitPower, if (now.voice) EyeStep.Why.VOICE_HIT else EyeStep.Why.HIT, steps)
    }

    /** Entre golpe y golpe: caer, o seguir a la voz. */
    private fun rest(
        us: Long,
        untilHit: Long,
        steps: MutableList<EyeStep>,
    ) {
        val age = us - (hit?.us ?: Long.MIN_VALUE / 4)
        if (age < 128_000) return
        val fall =
            hitPower *
                when {
                    hit?.accent == true -> 0f
                    age < 318_000 -> if (hitLoud) .6f else .45f
                    age < 748_000 -> if (hitLoud) .36f else .2f
                    else -> 0f
                }
        val quiet = us - voiceEndUs
        val voice =
            when {
                singing -> voicePower
                quiet < 140_000 -> voicePower * .8f
                quiet < 420_000 -> voicePower * .45f
                else -> 0f
            }
        val wanted = max(fall, voice)
        val shade = if (singing || voice > fall) voiceColor else if (fall > 0) hitColor else color
        val target = EyeColors.nearest(wanted)
        // Solo se manda algo si se va a notar: otro color, o un cambio claro de fuerza.
        val moved = abs((if (target < 0) 0f else EyeColors.LEVELS[target]) - (if (level < 0) 0f else EyeColors.LEVELS[level])) > .07f
        if (!moved && (shade == color || level < 0)) return
        if (us - lastStepUs < 118_000 || untilHit < 178_000) return
        // Subir de fuerza justo despues de un golpe se veria como otro golpe.
        val safe = if (target > level && us - lastHitUs < APART_US) level else target
        if (safe == level && shade == color) return
        emit(us, shade, if (safe < 0) 0f else EyeColors.LEVELS[safe], if (singing) EyeStep.Why.VOICE else EyeStep.Why.FALL, steps)
    }

    private fun emit(
        us: Long,
        shade: Int,
        power: Float,
        why: EyeStep.Why,
        steps: MutableList<EyeStep>,
    ) {
        val strength = EyeColors.nearest(power)
        if (!safe(us, EyeColors.shine(shade, strength))) return
        color = shade
        level = strength
        lastStepUs = us
        steps.add(EyeStep(us, color, level, why))
    }

    /**
     * Nunca mas de tres destellos en un segundo, pase lo que pase en la cancion. Un destello es subir
     * al menos una decima parte de toda la luz que puede dar, y volver a bajar.
     */
    private fun safe(
        us: Long,
        shine: Float,
    ): Boolean {
        if (rising) {
            turning = max(turning, shine)
            if (turning - shine < .1f) return true
            rising = false
            turning = shine
            return true
        }
        turning = min(turning, shine)
        if (shine - turning < .1f) return true
        while (flashes.isNotEmpty() && flashes.first() <= us - 1_000_000) flashes.removeFirst()
        if (flashes.size >= 3) return false
        flashes.addLast(us)
        rising = true
        turning = shine
        return true
    }

    /** Que tan llena esta la cancion alrededor de ese momento. */
    private fun volume(us: Long): Float = ear.level[min(ear.hops - 1, ear.hopAt(us) + 100)]

    private fun palette(): IntArray = (if (loud) EyeColors.LOUD else EyeColors.CALM).let { it[family % it.size] }

    private fun change(us: Long) {
        family++
        familyUs = us
        loud = volume(us) > .88f
    }

    // ---- La voz ----

    private fun listen(us: Long) {
        val k = ear.frameAt(us)
        if (k == frame || k < 2) return
        frame = k
        val here = (0..4).count { ear.note[k + it] >= 0 }
        val was = singing
        singing = if (was) here > 0 || ear.note[k + 5] >= 0 else here >= 4 && ear.sing[k + 2] > voiceTop * .12f
        if (was && !singing) voiceEndUs = us
        if (!singing) return
        val middle = middle(k - 2, k + 2)
        if (middle >= 0) {
            if (!was) {
                val pause = us - voiceEndUs
                if (pause > 450_000 && us - familyUs > 2_600_000 || us - familyUs > 9_000_000) change(us)
                if (pause > 450_000) around = middle
                held = middle
            } else if (abs(middle - held) >= .8f * EyeEar.PER_SEMITONE && lasts(middle, k)) {
                held = middle
            }
        }
        around += (held - around) * .017f
        glow(k)
    }

    /** De la nota y la fuerza de ahora salen el color y el brillo. */
    private fun glow(k: Long) {
        val strength = (ear.sing[k - 1] + ear.sing[k] + ear.sing[k + 1]) / 3
        val force = (1 + EyeEar.decibels(strength / voiceTop) / 18).coerceIn(0f, 1f)
        // Cuenta que tan aguda es la nota, y mas todavia si acaba de subir o de bajar.
        val turn = ((held - around) / EyeEar.PER_SEMITONE).coerceIn(-4f, 4f)
        val height = (height(held) + .04f * turn).coerceIn(0f, 1f)
        voicePower = .24f + .3f * height + .12f * force
        voiceColor = shade(height)
    }

    private fun shade(height: Float): Int {
        val scale = if (loud) EyeColors.VOICE_LOUD else EyeColors.VOICE_CALM
        val shades = scale[family % scale.size]
        return shades[(height * (shades.size - 1)).roundToInt()]
    }

    /** Una lectura suelta no es una nota: tiene que seguir ahi un ratito despues. */
    private fun lasts(
        note: Float,
        k: Long,
    ): Boolean {
        val later = middle(k + 1, k + 6)
        return later >= 0 && abs(later - note) < 1.5f * EyeEar.PER_SEMITONE
    }

    private fun entering(us: Long) {
        val k = ear.frameAt(us)
        val note = middle(k + 2, k + 7)
        if (note < 0 || !lasts(note, k + 3)) return
        held = note
        glow(k + 3)
    }

    /** La nota de en medio de un pedacito, o -1 si ahi nadie canta. */
    private fun middle(
        from: Long,
        to: Long,
    ): Float {
        val notes = (from..to).map { ear.note[it] }.filter { it >= 0 }.sorted()
        return if (notes.isEmpty()) -1f else notes[notes.size / 2]
    }

    /** Si la voz esta por entrar, el golpe que la recibe ya trae su color. */
    private fun soon(us: Long): Boolean {
        val k = ear.frameAt(us)
        if ((0..9).count { ear.note[k + it] >= 0 } < 5 || ear.sing[k + 6] < voiceTop * .12f) return false
        voiceColor = shade(height(middle(k, k + 9)))
        return true
    }

    /** Que tan aguda es una nota para quien canta: 0 lo mas grave que ha cantado, 1 lo mas agudo. */
    private fun height(note: Float): Float {
        val total = heardNotes.sum()
        if (total <= 0) return .5f
        var lo = 0
        var hi = 0
        var sum = 0.0
        for (n in heardNotes.indices) {
            sum += heardNotes[n]
            if (sum < total * .08) lo = n + 1
            if (sum < total * .92) hi = n + 1
        }
        val middle = (lo + hi) / 2f
        val half = max((hi - lo) / 2f, 4.5f * EyeEar.PER_SEMITONE)
        return ((note - middle) / half * .5f + .5f).coerceIn(0f, 1f)
    }

    /** Aprende el rango y la fuerza de la voz. Lo viejo pesa la mitad cada 45 segundos. */
    private fun count() {
        val until = ear.frames - 20
        counted = max(counted, ear.note.oldest)
        while (counted < until) {
            val n = ear.note[counted].toInt()
            if (n >= 0) {
                val s = ear.sing[counted]
                voiceTop = if (s > voiceTop) voiceTop + (s - voiceTop) * .2f else voiceTop * .9997f
                if (s > voiceTop * .2f) heardNotes[n] += weight
            }
            weight *= 1.0003
            if (weight > 1e6) {
                for (i in heardNotes.indices) heardNotes[i] /= weight
                weight = 1.0
            }
            counted++
        }
    }

    // ---- Los golpes ----

    private fun choose(): List<Hit> {
        val chosen = ArrayList<Hit>()

        fun take(all: List<Hit>) {
            for (h in all.sortedByDescending { it.strength }) {
                if (h.us > lastHitUs + APART_US && chosen.none { abs(it.us - h.us) < APART_US }) chosen.add(h)
            }
        }
        val drums = drums()
        val voices = voices()
        // Si la voz entra junto con la bateria, ese golpe vale mas. Si entra sola, compite como uno mas.
        val together =
            drums.map { d ->
                val v = voices.filter { abs(it.us - d.us) < 80_000 }.maxOfOrNull { it.strength } ?: 0f
                Hit(d.us, d.strength + .5f * v, d.bass, false)
            }
        take(together + voices.filter { v -> drums.none { abs(it.us - v.us) < 80_000 } })
        chosen.sortBy { it.us }
        // Lo que la voz pega entre golpe y golpe va como acento, si cabe.
        for (v in voices) {
            val at = chosen.count { it.us <= v.us }
            val before = chosen.getOrNull(at - 1)?.us ?: struck.lastOrNull() ?: 0L
            val after = chosen.getOrNull(at)?.us ?: Long.MAX_VALUE
            if (v.us <= ear.hopUs(doneHop) || v.us - before < 250_000 || after - v.us < 250_000) continue
            val near = struck.filter { it > v.us - 1_000_000 } + chosen.map { it.us }.filter { abs(it - v.us) < 1_000_000 } + v.us
            if (near.sorted().windowed(4).any { it[3] - it[0] < 1_000_000 }) continue
            chosen.add(at, Hit(v.us, v.strength, v.bass, voice = true, accent = true))
        }
        return chosen
    }

    private fun drums(): List<Hit> {
        val from = max(ear.bass.oldest, ear.hops - 900)
        val n = (ear.hops - from).toInt()
        if (n < 40) return emptyList()
        val low = jump(FloatArray(n) { ear.bass[from + it] })
        val high = jump(FloatArray(n) { ear.treble[from + it] })
        val total = FloatArray(n) { low[it] + .8f * high[it] }
        val peaks = peaks(smooth(total, 1.0), 8)
        if (peaks.isEmpty()) return emptyList()
        val floor = max(.09f, .2f * percentile(FloatArray(peaks.size) { total[peaks[it]] }, 90.0))
        return peaks.filter { total[it] > floor }.map { Hit(ear.hopUs(from + it), total[it], low[it] / (total[it] + 1e-9f), false) }
    }

    /** Cuanto salta la fuerza: lo que hay 50 ms despues menos lo que habia antes. */
    private fun jump(e: FloatArray): FloatArray {
        val g = smooth(e, .8)
        val scale = percentile(e, 95.0) + 1e-3f
        return FloatArray(e.size) { t ->
            if (t < 3 || t >= e.size - 5) {
                0f
            } else {
                var top = g[t]
                for (q in 1..5) top = max(top, g[t + q])
                max(0f, top - min(g[t - 1], min(g[t - 2], g[t - 3]))) / scale
            }
        }
    }

    private fun peaks(
        x: FloatArray,
        apart: Int,
    ): List<Int> {
        val found = (1 until x.size - 1).filter { x[it] > x[it - 1] && x[it] > x[it + 1] }
        val kept = ArrayList<Int>()
        for (p in found.sortedByDescending { x[it] }) if (kept.none { abs(it - p) < apart }) kept.add(p)
        return kept.sorted()
    }

    /** Cuando la voz hace de golpe: entra con fuerza, o salta a una nota mas aguda. */
    private fun voices(): List<Hit> {
        val from = max(max(3, ear.note.oldest + 3), ear.frames - 450)
        val n = (ear.frames - 6 - from).toInt()
        if (n < 9) return emptyList()
        val start = ear.hopAt(ear.frameUs(from)) - 6
        val front = FloatArray(max(0L, ear.hops - start).toInt()) { ear.front[start + it] }
        val scale = percentile(front, 95.0) + 1e-3f
        val soft = smooth(front, 1.0)
        val score =
            FloatArray(n) {
                val k = from + it
                if (ear.note[k + 1] < 0 || ear.note[k + 2] < 0 || ear.note[k + 3] < 0) return@FloatArray 0f
                val h = (ear.hopAt(ear.frameUs(k)) - start).toInt()
                if (h < 6 || h + 8 > soft.size) return@FloatArray 0f
                val enters = (0..7).maxOf { q -> soft[h + q] } - (1..6).minOf { q -> soft[h - q] }
                val after = max(ear.sing[k + 1], max(ear.sing[k + 2], ear.sing[k + 3]))
                val before = min(ear.sing[k - 1], min(ear.sing[k - 2], ear.sing[k - 3]))
                val climb = if (ear.note[k - 2] < 0) 1f else ((ear.note[k + 2] - ear.note[k - 2]) / EyeEar.PER_SEMITONE).coerceIn(0f, 5f)
                .8f * min(1f, enters / scale) + .4f * min(1f, max(0f, after - before) / voiceTop) + .06f * climb
            }
        return peaks(smooth(score, .8), 5).filter { score[it] > VOICE_HIT }.map { Hit(ear.frameUs(from + it) - 15_000, min(1f, score[it]), .5f, true) }
    }

    companion object {
        /** Dos golpes nunca van mas pegados que esto: a lo mas, tres por segundo. */
        private const val APART_US = 360_000L
        private const val AHEAD_US = 1_000_000L

        /** Lo que falta oir para estar seguro de un golpe y de una nota. */
        private const val MARGIN_US = 450_000L
        private const val VOICE_HIT = .65f
    }
}

/** Los colores que se ven bien en ese LED, y sus mezclas. */
internal object EyeColors {
    private const val AZUL = 0x0028FF
    private const val CELESTE = 0x0080FF
    private const val CIAN = 0x00FFFF
    private const val HIELO = 0xFFFFFF
    private const val LILA = 0x8C18FF
    private const val FUCSIA = 0xFF0090
    private const val ROSA = 0xFF2D64
    private const val DURAZNO = 0xFF5A18

    /** Fuerzas que se distinguen a simple vista. */
    val LEVELS = floatArrayOf(.12f, .18f, .26f, .36f, .48f, .6f, .72f, .86f, 1f)

    private val all = LinkedHashMap<Int, Int>()

    private fun id(rgb: Int): Int = all.getOrPut(rgb) { all.size }

    private fun three(vararg rgb: Int) = IntArray(3) { id(rgb[it]) }

    /** De grave a agudo, siempre de oscuro a claro, con una mezcla entre color y color. */
    private fun scale(vararg rgb: Int): IntArray =
        IntArray(rgb.size * 2 - 1) {
            val a = rgb[it / 2]
            val b = rgb[(it + 1) / 2]
            id((0..16 step 8).sumOf { s -> (((a shr s and 255) + (b shr s and 255)) / 2) shl s })
        }

    // Sin voz: (bajo, agudo, los dos a la vez).
    val CALM = arrayOf(three(AZUL, HIELO, CIAN), three(LILA, CIAN, ROSA), three(CELESTE, ROSA, HIELO), three(FUCSIA, CELESTE, CIAN))
    val LOUD = arrayOf(three(ROSA, CIAN, LILA), three(FUCSIA, HIELO, CELESTE), three(DURAZNO, CIAN, LILA))

    // Con voz.
    val VOICE_CALM = arrayOf(scale(AZUL, LILA, FUCSIA, ROSA, HIELO), scale(AZUL, CELESTE, CIAN, HIELO), scale(FUCSIA, LILA, CELESTE, CIAN, HIELO))
    val VOICE_LOUD = arrayOf(scale(LILA, FUCSIA, ROSA, DURAZNO, HIELO), scale(AZUL, LILA, FUCSIA, ROSA, HIELO))

    /** El celeste de fabrica del ojo. */
    val WINK = id(CIAN)

    fun nearest(power: Float): Int = if (power < .07f) -1 else LEVELS.indices.minBy { abs(LEVELS[it] - power) }

    /** Cuanta luz ve el ojo de una persona: el verde pesa mucho mas que el azul. */
    fun shine(
        color: Int,
        level: Int,
    ): Float = if (level < 0) 0f else shines[color] * LEVELS[level].pow(2.2f)

    private val shines: List<Float> by lazy {
        all.keys.map { rgb -> ((rgb shr 16 and 255) * .2126f + (rgb shr 8 and 255) * .7152f + (rgb and 255) * .0722f) / 255 }
    }

    /** Todos los colores en todas las fuerzas: el color c con la fuerza v es el numero c * 9 + v. */
    val table: List<Int> by lazy {
        all.keys.flatMap { rgb ->
            LEVELS.map { v -> (0..16 step 8).sumOf { s -> ((rgb shr s and 255) * v.pow(2.2f)).roundToInt() shl s } }
        }
    }
}
