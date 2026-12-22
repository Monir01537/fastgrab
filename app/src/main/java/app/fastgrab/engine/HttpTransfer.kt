package app.fastgrab.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Downloads one file over several connections at once.
 *
 * The file is cut into pieces and each connection takes the next free piece, so a slow
 * connection never holds up the rest. Data goes straight to disk through one 64 KB buffer
 * per connection, which keeps memory use the same for a 5 MB file and a 5 GB file.
 */
class HttpTransfer(
    private val address: String,
    private val workDir: File,
    private val connections: Int,
    private val limiter: RateLimiter,
    /** Wait before the first retry. It doubles each time. Tests make it short. */
    private val retryDelayMs: Long = 1000,
) : Transfer {

    private val part = File(workDir, "data.part")
    private val meta = File(workDir, "data.meta")
    private val open: MutableSet<HttpURLConnection> = Collections.synchronizedSet(HashSet())

    private val queueLock = Any()
    private val pending = ArrayDeque<Int>()
    private var liveWorkers = 0

    @Volatile private var cancelled = false
    @Volatile private var failure: Throwable? = null
    @Volatile private var map: PieceMap? = null
    @Volatile private var streamed = 0L
    @Volatile private var streamTotal = -1L
    @Volatile private var name: String? = null
    @Volatile private var source = address
    @Volatile private var stage = Stage.CONNECTING

    override fun cancel() {
        cancelled = true
        // disconnect() can block on the network, and this may be called from the main thread.
        Thread({ closeAll() }, "fg-cancel").start()
    }

    override fun progress(): Progress {
        val pieces = map
        return if (pieces != null) {
            Progress(pieces.downloaded(), pieces.total, cells = pieces.cells(CELLS), stage = stage, title = name)
        } else {
            Progress(streamed, streamTotal, stage = stage, title = name)
        }
    }

    override fun run(): List<File> {
        if (!workDir.isDirectory && !workDir.mkdirs()) throw IOException("Could not create the download folder")
        var restarted = false
        while (true) {
            try {
                return listOf(attempt())
            } catch (e: ContentChangedException) {
                if (restarted) throw e
                restarted = true
                part.delete()
                meta.delete()
                map = null
                failure = null
                source = address
            }
        }
    }

    private fun attempt(): File {
        stage = Stage.CONNECTING
        val remote = retrying { Http.probe(address, ::register) }
        name = remote.name
        source = remote.url
        stage = Stage.DOWNLOADING
        if (remote.supportsRanges) downloadPieces(remote) else downloadStream(remote)
        checkCancelled()
        stage = Stage.FINISHING
        val target = File(workDir, remote.name)
        if (!part.renameTo(target)) throw IOException("Could not save the finished file")
        meta.delete()
        return target
    }

    // ---- Several connections ------------------------------------------------------------

    private fun downloadPieces(remote: RemoteFile) {
        val saved = PieceMap.load(meta, remote.total, remote.validator)
            ?.takeIf { part.length() == remote.total }
        val pieces = saved ?: PieceMap(remote.total, PieceMap.pieceSizeFor(remote.total, connections))
        requireSpace(remote.total - pieces.downloaded())
        if (saved == null) {
            part.delete()
            RandomAccessFile(part, "rw").use { it.setLength(remote.total) }
            pieces.save(meta, remote.validator)
        }
        map = pieces

        val todo = (0 until pieces.count).filterNot(pieces::isComplete)
        if (todo.isEmpty()) return
        val workers = connections.coerceIn(1, MAX_CONNECTIONS).coerceAtMost(todo.size)
        val finished = CountDownLatch(workers)
        synchronized(queueLock) {
            pending.clear()
            pending.addAll(todo)
            liveWorkers = workers
        }
        repeat(workers) { index ->
            Thread(null, {
                try {
                    work(pieces, remote.validator)
                } catch (e: Throwable) {
                    fail(e)
                } finally {
                    finished.countDown()
                }
            }, "fg-http-$index", STACK_BYTES).start()
        }
        while (!finished.await(SAVE_EVERY_MS, TimeUnit.MILLISECONDS)) {
            runCatching { pieces.save(meta, remote.validator) }
        }
        runCatching { pieces.save(meta, remote.validator) }

        checkCancelled()
        failure?.let { throw it }
        if (pieces.downloaded() != remote.total) throw IOException("The download is incomplete")
    }

    private fun work(pieces: PieceMap, validator: String?) {
        val buffer = ByteArray(BUFFER_BYTES)
        RandomAccessFile(part, "rw").use { file ->
            while (true) {
                val piece = takePiece() ?: return
                var attempts = 0
                while (!pieces.isComplete(piece)) {
                    if (cancelled || failure != null) return
                    val before = pieces.done(piece)
                    try {
                        fetch(pieces, piece, validator, file, buffer)
                    } catch (e: IOException) {
                        if (cancelled) return
                        if (e is ContentChangedException) return fail(e)
                        if (e is HttpStatusException && source != address) {
                            // The address we were redirected to may have expired. Start from the original.
                            source = address
                        } else if (e is HttpStatusException) {
                            if (e.code in GONE) return fail(e)
                            // Too many connections for this server: carry on with fewer.
                            if (e.code in BUSY && retire(piece)) return
                        }
                        if (pieces.done(piece) > before) attempts = 0
                        if (++attempts > MAX_RETRIES) return fail(e)
                        pauseBeforeRetry(attempts, e)
                    }
                }
            }
        }
    }

    private fun fetch(pieces: PieceMap, piece: Int, validator: String?, file: RandomAccessFile, buffer: ByteArray) {
        val from = pieces.start(piece) + pieces.done(piece)
        val end = pieces.start(piece) + pieces.length(piece)
        val connection = Http.open(source, "bytes=$from-${end - 1}", validator, ::register)
        try {
            val code = connection.responseCode
            if (code == 200 || code == 416) throw ContentChangedException()
            if (code != 206) throw Http.statusError(connection, code)
            val range = connection.getHeaderField("Content-Range")
            val total = Http.totalFromContentRange(range)
            if (Http.startFromContentRange(range) != from || (total != -1L && total != pieces.total)) {
                throw ContentChangedException()
            }
            file.seek(from)
            var left = end - from
            connection.inputStream.use { input ->
                while (left > 0) {
                    if (cancelled || failure != null) return
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read < 0) throw IOException("The connection closed early")
                    file.write(buffer, 0, read)
                    pieces.add(piece, read)
                    left -= read
                    limiter.acquire(read) { cancelled }
                }
            }
        } finally {
            open.remove(connection)
            // A finished connection goes back to the pool and is reused for the next piece.
            if (!pieces.isComplete(piece)) connection.disconnect()
        }
    }

    /** Both of these change the queue and the worker count together, so no piece is ever forgotten. */
    private fun takePiece(): Int? = synchronized(queueLock) {
        if (cancelled || failure != null) return null
        val next = pending.removeFirstOrNull()
        if (next == null) liveWorkers--
        next
    }

    private fun retire(piece: Int): Boolean = synchronized(queueLock) {
        if (liveWorkers <= 1) return false
        liveWorkers--
        pending.addFirst(piece)
        true
    }

    // ---- One connection, for servers without resume support -----------------------------

    private fun downloadStream(remote: RemoteFile) {
        map = null
        meta.delete()
        streamTotal = remote.total
        requireSpace(remote.total)
        retrying {
            streamed = 0
            val connection = Http.open(source, onOpen = ::register)
            try {
                val code = connection.responseCode
                if (code != 200) throw Http.statusError(connection, code)
                part.outputStream().use { output ->
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            checkCancelled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            streamed += read
                            limiter.acquire(read) { cancelled }
                        }
                    }
                }
                if (remote.total >= 0 && streamed != remote.total) throw IOException("The connection closed early")
            } finally {
                open.remove(connection)
                connection.disconnect()
            }
        }
    }

    // ---- Shared helpers -----------------------------------------------------------------

    private fun <T> retrying(block: () -> T): T {
        var attempts = 0
        while (true) {
            checkCancelled()
            try {
                return block()
            } catch (e: IOException) {
                checkCancelled()
                if (e is HttpStatusException && e.code !in BUSY && e.code < 500) throw e
                if (e is HttpStatusException && e.code == 403) throw e
                if (++attempts > MAX_RETRIES) throw e
                pauseBeforeRetry(attempts, e)
            }
        }
    }

    private fun pauseBeforeRetry(attempt: Int, error: IOException) {
        val asked = (error as? HttpStatusException)?.retryAfterMs ?: 0
        val until = System.nanoTime() + maxOf(asked, retryDelayMs shl (attempt - 1).coerceAtMost(4)) * 1_000_000
        while (!cancelled && failure == null && System.nanoTime() < until) Thread.sleep(50)
    }

    private fun requireSpace(bytes: Long) {
        if (bytes > 0 && workDir.usableSpace < bytes + SPARE_BYTES) {
            throw IOException("Not enough free storage")
        }
    }

    private fun register(connection: HttpURLConnection) {
        open.add(connection)
        // Closes the gap between the check in the worker loop and this moment.
        if (cancelled) throw IOException("Cancelled")
    }

    private fun checkCancelled() {
        if (cancelled) throw TransferCancelled()
    }

    private fun fail(error: Throwable) {
        synchronized(queueLock) { if (failure == null) failure = error }
        closeAll()
    }

    private fun closeAll() {
        val connections = synchronized(open) { open.toList() }
        connections.forEach { runCatching { it.disconnect() } }
    }

    private companion object {
        const val MAX_CONNECTIONS = 16
        const val MAX_RETRIES = 6
        const val BUFFER_BYTES = 64 * 1024
        const val STACK_BYTES = 256L * 1024
        const val SAVE_EVERY_MS = 1500L
        const val SPARE_BYTES = 20L * 1024 * 1024
        const val CELLS = 40
        val GONE = setOf(401, 404, 410)
        val BUSY = setOf(403, 408, 429, 500, 502, 503, 504, 509)
    }
}
