package com.maxrave.media3.eye

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.Parcel
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.maxrave.logger.Logger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

// MZKXLF-HOOK: no borrar en merge - el ojo del nubia baila con la musica
/**
 * Hace bailar la luz del ojo trasero del nubia con lo que suena en Loved.
 *
 * El reproductor le pasa dos cosas: el audio, que llega casi 2 segundos antes de oirse, y por donde
 * va la cancion. Un hilo aparte decide las ordenes con [EyeDance] y las manda a su hora. Al pausar,
 * al apagar el boton o al cerrar la app, suelta la luz y el nubia vuelve a mandar en ella.
 */
@OptIn(UnstableApi::class)
internal object EyeLight {
    private const val TAG = "EyeLight"

    /** La orden tarda unos 20 ms en verse. */
    private const val LEAD_US = 20_000L
    private const val BLINK_NANOS = 200_000_000L
    private const val HOLD_NANOS = 1_000_000_000L
    private const val SONGS = 5

    /** Un pedazo de audio: izquierda, derecha, izquierda, derecha... */
    private class Sound(
        val id: String,
        val us: Long,
        val rate: Int,
        val pairs: FloatArray,
    )

    private class Song(
        val id: String,
        val rate: Int,
        val startUs: Long,
        before: Song?,
    ) {
        val ear: EyeEar = EyeEar(rate, startUs, before?.ear)
        val dance: EyeDance = EyeDance(ear, before?.dance)
        val steps = ArrayDeque<EyeStep>()
        var endUs = startUs
    }

    /** Solo despierta al hilo. */
    private val nudge = Any()
    private val inbox = LinkedBlockingQueue<Any>(600)
    private val clock = EyeClock()
    private val songs = ArrayDeque<Song>()

    @Volatile
    private var on = false

    @Volatile
    private var greet = false
    private var worker: Thread? = null
    private var alive = 0L

    /** Prende o apaga el baile. [wink]: que el ojo guine para avisar que ya te hizo caso. */
    @Synchronized
    fun turn(
        on: Boolean,
        wink: Boolean,
    ) {
        if (!EyeLamp.exists) return
        EyeLamp.open()
        greet = on && wink
        this.on = on
        if (on && worker == null) worker = thread(name = "EyeLight", isDaemon = true, priority = 8) { live() }
        inbox.offer(nudge)
    }

    /** Desde el hilo del reproductor: el audio que se va a oir en el microsegundo [us] de la cancion. */
    fun hear(
        id: String,
        pcm: ByteBuffer,
        us: Long,
        rate: Int,
        channels: Int,
        encoding: Int,
    ) {
        if (!on || us < 0 || channels < 1 || rate < 8000) return
        try {
            inbox.offer(Sound(id, us, rate, pairs(pcm, channels, encoding) ?: return))
        } catch (e: Exception) {
            // Quien llama tambien dibuja la forma de onda: un tropiezo del ojo no debe apagarla.
            Logger.w(TAG, "Eye light missed some audio: ${e::class.simpleName}")
        }
    }

    /** Las muestras en pares izquierda y derecha, sin mover el audio original; null si viene en otro formato. */
    private fun pairs(
        pcm: ByteBuffer,
        channels: Int,
        encoding: Int,
    ): FloatArray? {
        val bytes =
            when (encoding) {
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_24BIT -> 3
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
                else -> return null
            }
        val data = pcm.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
        val start = data.position()
        val frames = data.remaining() / (bytes * channels)

        fun sample(at: Int): Float =
            when (encoding) {
                C.ENCODING_PCM_16BIT -> data.getShort(at) / 32768f
                C.ENCODING_PCM_24BIT -> ((data.get(at).toInt() and 255) or (data.getShort(at + 1).toInt() shl 8)) / 8388608f
                C.ENCODING_PCM_32BIT -> data.getInt(at) / 2147483648f
                else -> data.getFloat(at).takeIf { it.isFinite() } ?: 0f
            }
        val right = if (channels > 1) bytes else 0
        val pairs = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val at = start + i * bytes * channels
            pairs[i * 2] = sample(at)
            pairs[i * 2 + 1] = sample(at + right)
        }
        return pairs
    }

    /** Desde el ciclo del reproductor: por donde va la cancion que se oye. */
    fun at(
        id: String,
        positionMs: Long,
        playing: Boolean,
        speed: Float,
    ) {
        if (on && clock.mark(id, positionMs, playing, speed, System.nanoTime())) inbox.offer(nudge)
    }

    /** La app se cierra: suelta la luz ahora mismo, sin esperar al hilo. */
    fun close() {
        on = false
        EyeLamp.close()
    }

    private fun live() {
        // Si la app se cerro de golpe la vez pasada, la luz pudo quedar prendida.
        EyeLamp.letGo(always = true)
        while (true) {
            try {
                val waitUs = tick(System.nanoTime())
                val news = if (waitUs < 0) inbox.take() else inbox.poll(waitUs, TimeUnit.MICROSECONDS)
                if (news is Sound) listen(news)
            } catch (e: Exception) {
                // El ojo nunca debe tumbar la musica.
                Logger.w(TAG, "Eye light skipped a beat: ${e::class.simpleName}")
                songs.clear()
            }
        }
    }

    /** Hace lo que toca en este instante y dice cuanto esperar; negativo es hasta que haya algo nuevo. */
    private fun tick(now: Long): Long {
        if (!on) {
            EyeLamp.letGo()
            songs.clear()
            inbox.removeAll { it is Sound }
            return -1
        }
        if (greet) {
            greet = false
            EyeLamp.wink()
            alive = System.nanoTime()
        }
        val here = clock.at(now)
        val song = here?.let { find(clock.id, it) }
        if (song == null) {
            if (!EyeLamp.held) return -1
            // Entre cancion y cancion hay un huequito: no vale la pena soltarla y volverla a tomar.
            if (now - alive > BLINK_NANOS) EyeLamp.dark()
            if (now - alive > HOLD_NANOS) EyeLamp.letGo()
            return 50_000
        }
        alive = now
        if (!EyeLamp.held) EyeLamp.take()
        song.steps.addAll(song.dance.plan(here))
        var due: EyeStep? = null
        while (song.steps.isNotEmpty() && song.steps.first().us - LEAD_US <= here) due = song.steps.removeFirst()
        if (due != null && here - due.us < 250_000) EyeLamp.show(due.color, due.level)
        val next = song.steps.firstOrNull() ?: return 50_000
        return ((next.us - LEAD_US - here) / clock.speed).toLong().coerceIn(500, 50_000)
    }

    /** Al repetir una cancion hay dos pedazos con el mismo nombre: sirve el que contiene este momento. */
    private fun find(
        id: String,
        us: Long,
    ): Song? = songs.lastOrNull { it.id == id && us >= it.startUs - 300_000 && us <= it.endUs + 300_000 }

    private fun listen(sound: Sound) {
        var song = songs.lastOrNull { it.id == sound.id && it.rate == sound.rate && abs(sound.us - it.endUs) <= 40_000 }
        if (song == null) {
            song = Song(sound.id, sound.rate, sound.us, songs.lastOrNull { it.id == sound.id })
            songs.addLast(song)
            while (songs.size > SONGS) songs.removeFirst()
        }
        song.ear.add(sound.pairs)
        song.endUs = sound.us + sound.pairs.size / 2 * 1_000_000L / sound.rate
    }
}

/**
 * La luz misma. MyOS la maneja con un servicio del sistema que atiende a cualquier app.
 * Un color se prende con su numero en una lista; aqui se le cambia la lista por [EyeColors.table]
 * mientras baila, y al soltarla se le devuelve la de fabrica.
 */
internal object EyeLamp {
    private const val SERVICE = "ColorfulLightService"
    private const val INTERFACE = "com.zte.hardware.IColorfulLightManager"

    // Los numeros de las dos funciones que se usan del servicio.
    private const val PREVIEW = 2
    private const val COLORS = 5
    private const val DARK = "04000000"
    private val factory = listOf(0xFF0000, 0xFF4500, 0xFF6F11, 0xFFFFFF, 0x7FFF00, 0x00FFFF, 0xFF7493)

    // Del 8 al 15 ya trae colores el sistema; los del baile empiezan en el 16.
    private val filler = listOf(0xFF00FF, 0xFF007E) + List(6) { 0xFFFFFF }
    private val first = factory.size + filler.size + 1

    private val service: IBinder? by lazy {
        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        runCatching {
            Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, SERVICE) as? IBinder
        }.getOrNull()
    }

    /** Falso en cualquier celular que no tenga esta luz. */
    val exists: Boolean get() = service != null

    @Volatile
    var held = false
        private set

    @Volatile
    private var closed = false
    private var last = DARK

    @Synchronized
    fun take() {
        if (closed || held) return
        colors(factory + filler + EyeColors.table)
        Thread.sleep(200) // la lista la lee otro hilo del sistema
        held = true
        last = ""
        dark()
    }

    @Synchronized
    fun show(
        color: Int,
        level: Int,
    ) = send(if (level < 0) DARK else "01002%03X".format(first + color * EyeColors.LEVELS.size + level))

    @Synchronized
    fun dark() = send(DARK)

    /** Le devuelve la luz al nubia. */
    @Synchronized
    fun letGo(always: Boolean = false) {
        if (!held && !always) return
        held = false
        preview(false, DARK)
        colors(factory)
    }

    /** Sin candado: lo llama la pantalla, y no debe esperar a que la luz termine de prenderse. */
    fun open() {
        closed = false
    }

    @Synchronized
    fun close() {
        letGo()
        closed = true
    }

    /** Dos parpadeos tranquilos en el celeste de su ojo. */
    fun wink() {
        take()
        val top = EyeColors.LEVELS.size - 1
        repeat(2) {
            show(EyeColors.WINK, top)
            Thread.sleep(320)
            dark()
            Thread.sleep(200)
        }
    }

    private fun send(code: String) {
        if (closed || !held || code == last) return
        last = code
        preview(true, code)
    }

    private fun preview(
        on: Boolean,
        code: String,
    ) = call(PREVIEW) {
        it.writeInt(if (on) 1 else 0)
        it.writeString(code)
    }

    private fun colors(list: List<Int>) =
        call(COLORS) { parcel ->
            parcel.writeString(list.joinToString(",", """{"enable":true,"low":true,"driver_color":[""", "]}") { "\"0x%06X\"".format(it) })
        }

    private fun call(
        what: Int,
        fill: (Parcel) -> Unit,
    ) {
        val question = Parcel.obtain()
        val answer = Parcel.obtain()
        try {
            question.writeInterfaceToken(INTERFACE)
            fill(question)
            service?.transact(what, question, answer, 0)
            answer.readException()
        } catch (e: Exception) {
            Logger.w("EyeLight", "The light did not answer: ${e::class.simpleName}")
        } finally {
            question.recycle()
            answer.recycle()
        }
    }
}
