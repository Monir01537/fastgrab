package app.fastgrab.engine

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Turns sound into an MP3 on all processor cores at once.
 *
 * MP3 encoders use a single core. So the sound is cut into parts, and each core works on one.
 * All parts keep the frame grid of the whole recording, and every part begins a little early. The
 * frames from that warm-up are dropped, which leaves the same frames that one long run would make,
 * and no gap or click where two parts meet.
 */
class Mp3Maker(
    private val input: File,
    private val folder: File,
    private val output: File,
    private val title: String,
    private val sound: Mp4Join.Sound,
    private val workers: Int,
    /** Starts FFmpeg with these arguments. What it prints must arrive on its standard output. */
    private val ffmpeg: (List<String>) -> Process,
) {
    private val running = HashSet<Process>()
    @Volatile private var cancelled = false

    private val frames = ceil(sound.seconds * sound.sampleRate / SAMPLES).toInt()

    /** How many frames each part adds to the result. */
    private val partFrames =
        (frames / (workers * 3)).coerceIn((MIN_SECONDS * sound.sampleRate / SAMPLES).roundToInt(), (MAX_SECONDS * sound.sampleRate / SAMPLES).roundToInt())
    private val parts = maxOf(1, frames / partFrames)
    private val done = AtomicLongArray(parts)

    /** From 0 to 1. */
    val progress: Float get() = ((0 until parts).sumOf { done[it] } / 1e6 / sound.seconds).toFloat().coerceIn(0f, 1f)

    fun cancel() {
        cancelled = true
        synchronized(running) { running.forEach { it.destroy() } }
    }

    fun run() {
        folder.mkdirs()
        val pool = Executors.newFixedThreadPool(workers.coerceIn(1, parts))
        try {
            val waiting = (0 until parts).map { index -> pool.submit(Callable { encode(index) }) }
            Mp3File(output, title, (sound.seconds * sound.sampleRate).roundToLong()).use { result ->
                waiting.forEachIndexed { index, part ->
                    val file = part.get()
                    val skip = if (index == 0) 0 else LEAD
                    result.add(file, skip, if (index == parts - 1) Int.MAX_VALUE else partFrames)
                    file.delete()
                }
            }
        } catch (e: ExecutionException) {
            if (cancelled) throw TransferCancelled()
            throw e.cause ?: e
        } finally {
            val finished = !cancelled && output.isFile
            synchronized(running) { running.forEach { it.destroy() } }
            pool.shutdownNow()
            if (!finished) output.delete()
        }
        if (cancelled) {
            output.delete()
            throw TransferCancelled()
        }
    }

    private fun encode(index: Int): File {
        val file = File(folder, "part$index.mp3")
        val from = index.toLong() * partFrames - if (index == 0) 0 else LEAD
        val start = if (from == 0L) emptyList() else listOf("-ss", seconds(from))
        val length = if (index == parts - 1) emptyList() else {
            listOf("-t", seconds(partFrames.toLong() + TAIL + if (index == 0) 0 else LEAD))
        }
        // For very long recordings the encoder's faster mode halves the time.
        val speed = if (sound.seconds > LONG_SECONDS) listOf("-compression_level", "7") else emptyList()
        val process = ffmpeg(
            listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-nostats", "-progress", "pipe:1", "-y") + start +
                listOf("-i", input.path, "-map", "0:a:0", "-vn") + length +
                listOf("-ar", "${sound.sampleRate}", "-threads", "1", "-c:a", "libmp3lame", "-q:a", "2") + speed +
                // Without the reservoir every frame stands on its own, so parts can be cut anywhere.
                listOf("-reservoir", "0", "-write_xing", "0", "-id3v2_version", "0", "-f", "mp3", file.path),
        )
        synchronized(running) { running += process }
        try {
            if (cancelled) {
                process.destroy()
                throw TransferCancelled()
            }
            val problems = StringBuilder()
            process.inputStream.bufferedReader().forEachLine { line ->
                val time = progressMicros(line)
                if (time != null) done[index] = time else if (!isProgress(line)) problems.appendLine(line)
            }
            if (process.waitFor() != 0) throw IOException("The MP3 could not be made. ${problems.lines().firstOrNull().orEmpty()}".trim())
        } finally {
            synchronized(running) { running -= process }
        }
        return file
    }

    private fun seconds(frame: Long) = "%.6f".format(Locale.ROOT, frame * SAMPLES.toDouble() / sound.sampleRate)

    companion object {
        private const val SAMPLES = 1152
        private const val LEAD = 14
        private const val TAIL = 6
        private const val MIN_SECONDS = 20.0
        private const val MAX_SECONDS = 240.0
        private const val LONG_SECONDS = 20 * 60

        /** The frame grid is only known for these. Everything else goes through FFmpeg in one piece. */
        fun canSplit(sound: Mp4Join.Sound): Boolean =
            sound.even && sound.sampleRate in setOf(32_000, 44_100, 48_000) && sound.seconds >= 2 * MIN_SECONDS

        private val report = Regex("[a-z0-9_]+=.*")

        /** True for lines of FFmpeg's progress report. The others are problems. */
        fun isProgress(line: String): Boolean = report.matches(line)

        /** How far FFmpeg is, from one line of its progress report. Null for all other lines. */
        fun progressMicros(line: String): Long? =
            if (line.startsWith("out_time_us=")) line.substring(12).trim().toLongOrNull()?.coerceAtLeast(0) else null
    }
}

/** Writes MP3 frames, and at the end the header that tells players how long the music is and where to jump to. */
private class Mp3File(private val file: File, title: String, private val samples: Long) : AutoCloseable {
    private val out = BufferedOutputStream(file.outputStream(), 256 * 1024)
    private val tag = id3(title)
    private var header: ByteArray? = null
    private var headerSize = 0
    private var count = 0
    private var bytes = 0L

    /** Where every 32nd frame starts, for jumping. */
    private var places = IntArray(1024)

    init {
        out.write(tag)
    }

    fun add(part: File, skip: Int, limit: Int) {
        BufferedInputStream(part.inputStream(), 256 * 1024).use { input ->
            val frame = ByteArray(MAX_FRAME)
            var number = 0
            while (number < skip + limit.toLong()) {
                val size = read(input, frame)
                if (size == 0) break
                if (number++ < skip) continue
                if (header == null) reserve(frame)
                if (count % EVERY == 0) {
                    if (count / EVERY == places.size) places = places.copyOf(places.size * 2)
                    places[count / EVERY] = bytes.toInt()
                }
                out.write(frame, 0, size)
                bytes += size
                count++
            }
            if (limit != Int.MAX_VALUE && number < skip + limit) throw IOException("A part of the music is missing")
        }
    }

    /** Leaves room for the header, which looks like a silent frame. Its numbers are only known at the end. */
    private fun reserve(first: ByteArray) {
        val head = first.copyOf(4)
        head[1] = (head[1].toInt() or 1).toByte() // No checksum.
        // 128 kbit/s gives a frame that has room for the table at every sample rate.
        head[2] = ((head[2].toInt() and 0x0C) or 0x90).toByte()
        headerSize = size(head)
        header = head
        out.write(ByteArray(headerSize))
        bytes = headerSize.toLong()
    }

    override fun close() {
        out.close()
        val head = header ?: return
        val mono = head[3].toInt() and 0xC0 == 0xC0
        val frame = ByteArray(headerSize)
        System.arraycopy(head, 0, frame, 0, 4)
        var at = 4 + if (mono) 17 else 32
        fun text(value: String) = value.forEach { frame[at++] = it.code.toByte() }
        fun int(value: Int) = repeat(4) { frame[at++] = (value ushr (24 - it * 8)).toByte() }
        text("Xing")
        int(0xF) // Frames, bytes, the table and the quality.
        int(count)
        int(bytes.toInt())
        repeat(100) { percent ->
            val place = places[(count.toLong() * percent / 100 / EVERY).toInt()]
            frame[at++] = (place * 256L / bytes).coerceAtMost(255).toInt().toByte()
        }
        int(80)
        text("LAME     ")
        // The encoder adds a moment of silence at both ends. Players that know how much leave it out.
        at += 12
        val end = (count * 1152L - DELAY - samples).coerceIn(0, 4095).toInt()
        val silence = (DELAY shl 12) or end
        repeat(3) { frame[at++] = (silence ushr (16 - it * 8)).toByte() }
        java.io.RandomAccessFile(file, "rw").use {
            it.seek(tag.size.toLong())
            it.write(frame)
        }
    }

    private fun read(input: InputStream, frame: ByteArray): Int {
        if (fill(input, frame, 0, 4) < 4) return 0
        val size = size(frame)
        if (fill(input, frame, 4, size) < size) return 0
        return size
    }

    private fun fill(input: InputStream, into: ByteArray, from: Int, to: Int): Int {
        var at = from
        while (at < to) {
            val read = input.read(into, at, to - at)
            if (read < 0) break
            at += read
        }
        return at
    }

    /** The length of a frame, from its first four bytes. */
    private fun size(head: ByteArray): Int {
        val second = head[1].toInt() and 0xFF
        val third = head[2].toInt() and 0xFF
        if (head[0].toInt() and 0xFF != 0xFF || second and 0xFE != 0xFA) throw IOException("The MP3 could not be put together")
        val rate = RATES.getOrNull(third shr 2 and 3) ?: throw IOException("The MP3 could not be put together")
        val kbps = KBPS.getOrNull(third shr 4) ?: throw IOException("The MP3 could not be put together")
        return 144_000 * kbps / rate + (third shr 1 and 1)
    }

    private companion object {
        const val EVERY = 32
        const val MAX_FRAME = 2048
        const val DELAY = 576
        val RATES = intArrayOf(44_100, 48_000, 32_000)
        val KBPS = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)

        /** The title, in the form every player reads. */
        fun id3(title: String): ByteArray {
            val text = byteArrayOf(1) + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + title.toByteArray(Charsets.UTF_16LE)
            val frame = "TIT2".toByteArray() + ByteArray(4) { (text.size ushr (24 - it * 8)).toByte() } + ByteArray(2) + text
            // The size of the whole tag uses 7 bits of each byte.
            val size = ByteArray(4) { (frame.size ushr (21 - it * 7) and 0x7F).toByte() }
            return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + size + frame
        }
    }
}
