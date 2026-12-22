package app.fastgrab.engine

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch

/**
 * Downloads a video straight from the site's servers, picture and sound at the same time,
 * then hands both to [finish] to be joined into one file.
 */
class DirectMedia(
    private val plan: Plan,
    private val workDir: File,
    connections: Int,
    limiter: RateLimiter,
    /** Looks the video up again when its addresses have expired. Null when that is not possible. */
    renew: () -> Plan?,
    private val finish: (inputs: List<File>, workDir: File) -> File,
    retryDelayMs: Long = 1000,
    /** What the servers said moments ago, by address. */
    known: (Link) -> RemoteFile? = { null },
    private val onFirstData: () -> Unit = {},
) : Transfer {

    private val parts: List<HttpTransfer> = plan.streams.mapIndexed { index, stream ->
        HttpTransfer(
            original = stream.link!!,
            workDir = folder(index),
            // Sound is small. A few connections keep it from finishing last.
            connections = if (index == 0) connections else maxOf(2, connections / 4),
            limiter = limiter,
            saveAs = NAME,
            renew = {
                renew()?.streams?.getOrNull(index)?.link ?: throw IOException("The video is no longer available")
            },
            retryDelayMs = retryDelayMs,
            known = known(stream.link),
            onFirstData = { if (index == 0) onFirstData() },
        )
    }

    /** The most connections that were open at the same time. */
    val used: Int get() = parts.sumOf { it.used }

    @Volatile private var finishing = false
    @Volatile private var cancelled = false

    override fun cancel() {
        cancelled = true
        parts.forEach { it.cancel() }
    }

    override fun run(): List<File> {
        val errors = arrayOfNulls<Throwable>(parts.size)
        val finished = CountDownLatch(parts.size)
        parts.forEachIndexed { index, part ->
            Thread({
                try {
                    // Already complete from before a pause.
                    if (!File(folder(index), NAME).isFile) part.run()
                } catch (e: Throwable) {
                    errors[index] = e
                    parts.forEach { if (it !== part) it.cancel() }
                } finally {
                    finished.countDown()
                }
            }, "fg-stream-$index").start()
        }
        finished.await()
        if (cancelled) throw TransferCancelled()
        // When one stream fails the other is stopped. Report the failure, not the stop.
        errors.firstOrNull { it != null && it !is TransferCancelled }?.let { throw it }
        errors.firstOrNull { it != null }?.let { throw it }
        finishing = true
        val result = finish(parts.indices.map { File(folder(it), NAME) }, workDir)
        if (cancelled) throw TransferCancelled()
        return listOf(result)
    }

    override fun progress(): Progress {
        val all = parts.mapIndexed { index, part ->
            val done = File(folder(index), NAME)
            val now = part.progress()
            if (now.downloaded == 0L && done.isFile) Progress(done.length(), done.length()) else now
        }
        val total = all.mapIndexed { index, it -> if (it.total > 0) it.total else maxOf(plan.streams[index].bytes, 0) }.sum()
        val cells = all.mapNotNull { it.cells }.takeIf { it.size == all.size }
        return Progress(
            downloaded = all.sumOf { it.downloaded },
            total = if (total > 0) total else -1,
            cells = when {
                cells == null -> null
                cells.size == 1 -> cells[0]
                // Picture first, then a short section for the sound.
                else -> shrink(cells[0], 34) + shrink(cells[1], 6)
            },
            stage = when {
                finishing -> Stage.FINISHING
                all.any { it.stage != Stage.CONNECTING } -> Stage.DOWNLOADING
                else -> Stage.CONNECTING
            },
        )
    }

    private fun folder(index: Int) = File(workDir, "stream$index")

    private fun shrink(cells: FloatArray, size: Int): FloatArray =
        if (cells.size <= size) cells
        else FloatArray(size) { cell ->
            val from = cell * cells.size / size
            val to = (cell + 1) * cells.size / size
            (from until to).map { cells[it] }.average().toFloat()
        }

    private companion object {
        const val NAME = "stream"
    }
}
