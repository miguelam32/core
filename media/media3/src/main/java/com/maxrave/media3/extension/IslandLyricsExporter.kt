package com.maxrave.media3.extension

import com.maxrave.domain.data.model.metadata.Line
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

// MZKXLF-HOOK: no borrar en merge - manda a Smart Island la linea que se esta cantando, por UDP a 127.0.0.1:4216
internal object IslandLyricsExporter {
    private const val PORT = 4216

    private class SungLine(val startMs: Long, val endMs: Long, val words: String)

    private val socket by lazy { DatagramSocket() }
    private val address by lazy { InetAddress.getByName("127.0.0.1") }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "IslandLyricsExporter").apply { isDaemon = true }
    }

    @Volatile
    private var lines: List<SungLine> = emptyList()

    fun clear() {
        lines = emptyList()
    }

    fun setLines(source: List<Line>) {
        val timed = source
            .mapNotNull { line -> line.startTimeMs.toLongOrNull()?.let { it to line } }
            .sortedBy { it.first }
        // Letra sin tiempos (todo en 0): no se puede saber que linea va, mejor no mandar nada.
        if (timed.none { it.first > 0L }) {
            clear()
            return
        }
        lines = timed.mapIndexed { i, (start, line) ->
            val next = timed.getOrNull(i + 1)?.first ?: (start + LAST_LINE_MS)
            val end = line.endTimeMs.toLongOrNull()?.takeIf { it > start && it < next } ?: next
            SungLine(start, end, line.words)
        }
    }

    /** Cada paquete se entiende solo: NOW|posicion|inicio|fin|palabras. */
    fun sendNow(positionMs: Long) {
        val line = lines.lastOrNull { it.startMs <= positionMs } ?: return
        // La linea se queda un ratito despues de cantarse y luego se va (partes instrumentales).
        if (positionMs > line.endMs + LINGER_MS) return
        val payload = "NOW|$positionMs|${line.startMs}|${line.endMs}|${line.words}".toByteArray(Charsets.UTF_8)
        worker.execute {
            try {
                socket.send(DatagramPacket(payload, payload.size, address, PORT))
            } catch (_: Exception) {
            }
        }
    }

    private const val LAST_LINE_MS = 6_000L
    private const val LINGER_MS = 1_500L
}
