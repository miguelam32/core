package com.maxrave.media3.eye

import kotlin.math.abs

// MZKXLF-HOOK: no borrar en merge - el ojo del nubia baila con la musica
/** Sabe en que punto va la cancion en cualquier instante, con lo que el reproductor dice cada 50 ms. */
internal class EyeClock {
    private val offsets = LongArray(20)
    private var count = 0
    private var doubts = 0
    private var lastMs = -1L
    private var seen = Long.MIN_VALUE / 4

    @Volatile
    var id = ""
        private set

    @Volatile
    var speed = 1f
        private set

    /** Devuelve true si la cancion acaba de arrancar. */
    @Synchronized
    fun mark(
        id: String,
        positionMs: Long,
        playing: Boolean,
        speed: Float,
        nanos: Long,
    ): Boolean {
        if (id != this.id || speed != this.speed) {
            forget()
            this.id = id
            this.speed = speed
        }
        if (!playing) {
            forget()
            return false
        }
        // Mientras el numero no se mueve, todavia no suena nada.
        val still = positionMs == lastMs
        val first = lastMs < 0
        lastMs = positionMs
        if (still || first) return false
        seen = nanos
        val offset = nanos / 1000 - (positionMs * 1000 / speed).toLong()
        if (count > 0 && abs(offset - settled()) > 150_000) {
            // Un salto en la cancion se confirma con dos avisos seguidos.
            if (++doubts < 2) return false
            count = 0
        }
        doubts = 0
        offsets[count++ % offsets.size] = offset
        return count == 1
    }

    /** Microsegundo de la cancion que se oye en ese instante, o null si no esta sonando. */
    @Synchronized
    fun at(nanos: Long): Long? =
        if (count == 0 || nanos - seen > 900_000_000L) null else ((nanos / 1000 - settled()) * speed.toDouble()).toLong()

    private fun forget() {
        count = 0
        doubts = 0
        lastMs = -1
    }

    /** El aviso a veces llega tarde, nunca antes: por eso no se usa el promedio, sino uno de los mas rapidos. */
    private fun settled(): Long {
        val known = offsets.copyOf(minOf(count, offsets.size)).also { it.sort() }
        return known[(known.size - 1) * 3 / 10]
    }
}
