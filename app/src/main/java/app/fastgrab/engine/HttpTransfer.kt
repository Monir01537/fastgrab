package app.fastgrab.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads one file over several connections at once.
 *
 * It begins with a few connections and adds more for as long as that makes it faster.
 * Each connection gets its own stretch of the file and streams through it without stopping.
 * One that finishes early takes over half of the longest stretch that is left, so every
 * connection stays busy until the very end. Data goes straight to disk through one 64 KB
 * buffer per connection, so memory use is the same for a 5 MB file and a 5 GB file.
 */
class HttpTransfer(
    private val original: Link,
    private val workDir: File,
    private val connections: Int,
    private val limiter: RateLimiter,
    /** Name for the finished file. Null takes the name from the server. */
    private val saveAs: String? = null,
    /** Fetches a new address when the current one has expired. */
    private val renew: (() -> Link)? = null,
    /** Wait before the first retry. It doubles each time. Tests make it short. */
    private val retryDelayMs: Long = 1000,
    /** What the server said about this file moments ago. Saves asking again. */
    known: RemoteFile? = null,
    /** Called once, when the first data arrives. */
    private val onFirstData: () -> Unit = {},
) : Transfer {

    /** Pieces from [next] up to, but not including, [end]. Only the first may be partly done. */
    private class Stretch(var next: Int, var end: Int) {
        val size get() = end - next

        // For spotting connections that crawl.
        @Volatile var connection: HttpURLConnection? = null
        @Volatile var received = 0L

        /** Set once another worker has taken over. Whatever still arrives here is ignored. */
        @Volatile var abandoned = false
        var seen = 0L
        var strikes = 0
    }

    private val part = File(workDir, "data.part")
    private val meta = File(workDir, "data.meta")
    private val open: MutableSet<HttpURLConnection> = Collections.synchronizedSet(HashSet())

    private val queueLock = Any()
    private val waiting = ArrayDeque<Stretch>()
    private val active = ArrayList<Stretch>()
    private var liveWorkers = 0

    private var received = 0L
    private var lastReceived = 0L
    private var typical = 0L
    private var replacements = 0
    @Volatile private var retired = false

    /** The most connections that were open at the same time. */
    @Volatile var used = 0
        private set
    private val started = AtomicBoolean()
    private var known: RemoteFile? = known

    private val renewLock = Any()
    private var renewals = 0

    @Volatile private var cancelled = false
    @Volatile private var failure: Throwable? = null
    @Volatile private var map: PieceMap? = null
    @Volatile private var streamed = 0L
    @Volatile private var streamTotal = -1L
    @Volatile private var name: String? = saveAs
    @Volatile private var base = original
    @Volatile private var source = original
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
                synchronized(queueLock) { failure = null }
                source = base
            }
        }
    }

    private fun attempt(): File {
        stage = Stage.CONNECTING
        val remote = known?.takeIf { it.supportsRanges } ?: retrying { Http.probe(source.url, source.headers, ::register) }
        // Only trusted once. If it turns out to be wrong, the next attempt asks the server.
        known = null
        if (saveAs == null) name = remote.name
        source = Link(remote.url, source.headers)
        stage = Stage.DOWNLOADING
        if (remote.supportsRanges) downloadPieces(remote) else downloadStream(remote)
        checkCancelled()
        stage = Stage.FINISHING
        val target = File(workDir, saveAs ?: remote.name)
        if (!part.renameTo(target)) throw IOException("Could not save the finished file")
        meta.delete()
        return target
    }

    // ---- Several connections ------------------------------------------------------------

    private fun downloadPieces(remote: RemoteFile) {
        // A renewed address can lead to another server with its own ETag, so only the size counts there.
        val validator = if (renew == null) remote.validator else null
        val saved = PieceMap.load(meta, remote.total, validator)?.takeIf { part.length() == remote.total }
        val pieces = saved ?: PieceMap(remote.total, PieceMap.pieceSizeFor(remote.total))
        requireSpace(remote.total - pieces.downloaded())
        if (saved == null) {
            part.delete()
            RandomAccessFile(part, "rw").use { it.setLength(remote.total) }
            pieces.save(meta, validator)
        }
        map = pieces

        val limit = connections.coerceIn(1, MAX_CONNECTIONS)
        val stretches = divide(pieces, minOf(limit, FIRST_CONNECTIONS))
        if (stretches.isEmpty()) return
        var workers = minOf(limit, FIRST_CONNECTIONS, stretches.size)
        used = workers
        val finished = Semaphore(0)
        synchronized(queueLock) {
            waiting.clear()
            waiting.addAll(stretches)
            active.clear()
            liveWorkers = workers
            received = 0
            lastReceived = 0
        }
        val start = {
            Thread(null, {
                val counts = try {
                    work(pieces, validator)
                } catch (e: Throwable) {
                    fail(e)
                    true
                }
                // An abandoned worker passed its place on to the one that replaced it.
                if (counts) finished.release()
            }, "fg-http", STACK_BYTES).start()
        }
        repeat(workers) { start() }
        val tuner = Tuner(FIRST_CONNECTIONS, limit)
        var ticks = 0
        var lastBytes = 0L
        var lastTime = System.nanoTime()
        while (!finished.tryAcquire(workers, TICK_MS, TimeUnit.MILLISECONDS)) {
            if (++ticks % 2 == 0) {
                runCatching { pieces.save(meta, validator) }
                repeat(abandonCrawling(workers)) { start() }
            }
            if (limiter.bytesPerSecond > 0) continue
            if (retired) tuner.stop()
            val bytes = synchronized(queueLock) { received }
            val now = System.nanoTime()
            val extra = tuner.grow(workers, (bytes - lastBytes) / ((now - lastTime) / 1e9))
            lastBytes = bytes
            lastTime = now
            repeat(extra) {
                if (joinWork()) {
                    workers++
                    used = workers
                    start()
                }
            }
        }
        runCatching { pieces.save(meta, validator) }

        checkCancelled()
        failure?.let { throw it }
        if (pieces.downloaded() != remote.total) throw IOException("The download is incomplete")
    }

    /** Makes room for one more worker. Returns false when there is nothing left to share. */
    private fun joinWork(): Boolean = synchronized(queueLock) {
        if (cancelled || failure != null || liveWorkers == 0) return false
        if (waiting.isEmpty() && active.none { it.size >= 2 }) return false
        liveWorkers++
        true
    }

    /** Cuts everything that is still missing into about [parts] stretches of similar length. */
    private fun divide(pieces: PieceMap, parts: Int): List<Stretch> {
        val result = ArrayList<Stretch>()
        for (piece in 0 until pieces.count) {
            if (pieces.isComplete(piece)) continue
            val last = result.lastOrNull()
            // A partly finished piece has to come first in its stretch.
            if (last != null && last.end == piece && pieces.done(piece) == 0L) last.end++ else result += Stretch(piece, piece + 1)
        }
        while (result.size < parts) {
            val longest = result.maxByOrNull { it.size } ?: break
            if (longest.size < 2) break
            result += splitOff(longest)
        }
        return result.sortedBy { it.next }
    }

    private fun splitOff(stretch: Stretch): Stretch {
        val middle = stretch.next + (stretch.size + 1) / 2
        return Stretch(middle, stretch.end).also { stretch.end = middle }
    }

    /** Returns false when another worker took over from this one. */
    private fun work(pieces: PieceMap, validator: String?): Boolean {
        val buffer = ByteArray(BUFFER_BYTES)
        RandomAccessFile(part, "rw").use { file ->
            while (true) {
                val stretch = takeStretch() ?: return true
                var attempts = 0
                while (synchronized(queueLock) { stretch.size > 0 }) {
                    if (stretch.abandoned) return false
                    if (cancelled || failure != null) return true
                    val link = source
                    val before = stretch.received
                    try {
                        fetch(pieces, stretch, link, validator, file, buffer)
                        attempts = 0
                    } catch (e: Exception) {
                        if (stretch.abandoned) return false
                        if (cancelled) return true
                        val moved = stretch.received > before
                        val status = (e as? HttpStatusException)?.code
                        when {
                            e is ContentChangedException -> {
                                fail(e)
                                return true
                            }
                            // The address we were redirected to may have expired. Start from the original.
                            status != null && link.url != base.url -> source = base
                            status in EXPIRED && renewed(link) -> Unit
                            // Too many connections for this server: carry on with fewer.
                            (status in BUSY || (e is SocketTimeoutException && !moved)) && retire(stretch) -> return true
                            status in GONE -> {
                                fail(e)
                                return true
                            }
                        }
                        if (moved) attempts = 0
                        if (++attempts > MAX_RETRIES) {
                            fail(e)
                            return true
                        }
                        pauseBeforeRetry(attempts, e)
                    }
                }
                synchronized(queueLock) { active -= stretch }
            }
        }
    }

    private fun fetch(
        pieces: PieceMap, stretch: Stretch, link: Link, validator: String?, file: RandomAccessFile, buffer: ByteArray,
    ) {
        var piece: Int
        val last: Int
        synchronized(queueLock) {
            piece = stretch.next
            // Some video servers slow down very long requests, so ask for a few megabytes at a time.
            last = minOf(stretch.end, piece + (MAX_REQUEST / pieces.pieceSize).toInt().coerceAtLeast(1)) - 1
        }
        val from = pieces.start(piece) + pieces.done(piece)
        val to = pieces.start(last) + pieces.length(last)
        val connection = Http.open(link.url, "bytes=$from-${to - 1}", validator, link.headers) {
            stretch.connection = it
            register(it)
        }
        var complete = false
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
            var left = pieces.length(piece) - pieces.done(piece)
            val input = connection.inputStream
            while (true) {
                if (cancelled || failure != null) return
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (read < 0) throw IOException("The connection closed early")
                if (stretch.abandoned) return
                file.write(buffer, 0, read)
                left -= read
                var mine = true
                synchronized(queueLock) {
                    if (stretch.abandoned) return
                    pieces.add(piece, read)
                    received += read
                    if (left == 0L) {
                        stretch.next = piece + 1
                        mine = stretch.size > 0
                    }
                }
                stretch.received += read
                if (started.compareAndSet(false, true)) onFirstData()
                limiter.acquire(read) { cancelled }
                if (left > 0) continue
                if (piece == last) {
                    complete = input.read() < 0
                    return
                }
                // Another connection took over the rest of this stretch.
                if (!mine) return
                piece++
                left = pieces.length(piece)
            }
        } finally {
            open.remove(connection)
            // A connection that was read to the end goes back to the pool and is used again.
            if (complete) runCatching { connection.inputStream.close() } else connection.disconnect()
        }
    }

    /**
     * Now and then a connection gets stuck or crawls while the others are fine. Its work goes to a
     * new connection, which is much faster than waiting. Returns how many new workers to start.
     */
    private fun abandonCrawling(workers: Int): Int {
        if (limiter.bytesPerSecond > 0) return 0
        val lost = ArrayList<HttpURLConnection?>()
        synchronized(queueLock) {
            if (cancelled || failure != null) return 0
            val now = active.toList()
            val amounts = now.map { stretch ->
                val received = stretch.received
                (received - stretch.seen).also { stretch.seen = received }
            }
            // What one connection manages on average, counting those that have already finished.
            val total = received
            typical = maxOf((total - lastReceived) / workers, typical * 9 / 10)
            lastReceived = total
            now.forEachIndexed { index, stretch ->
                stretch.strikes = if (amounts[index] < typical / 6) stretch.strikes + 1 else 0
                if (stretch.strikes >= 2 && stretch.size > 0 && replacements < MAX_REPLACEMENTS) {
                    replacements++
                    stretch.abandoned = true
                    active -= stretch
                    waiting.addFirst(Stretch(stretch.next, stretch.end))
                    lost += stretch.connection
                }
            }
        }
        // Closing may block until the stuck read ends, so do it on the side.
        if (lost.isNotEmpty()) Thread({ lost.forEach { runCatching { it?.disconnect() } } }, "fg-close").start()
        return lost.size
    }

    /**
     * The next stretch to work on. When none is waiting, it takes half of the longest one in progress.
     * The queue and the worker count always change together, so no stretch is ever forgotten.
     */
    private fun takeStretch(): Stretch? = synchronized(queueLock) {
        if (cancelled || failure != null) return null
        val next = waiting.removeFirstOrNull()
            ?: active.maxByOrNull { it.size }?.takeIf { it.size >= 2 }?.let(::splitOff)
        if (next == null) liveWorkers-- else active += next
        next
    }

    private fun retire(stretch: Stretch): Boolean = synchronized(queueLock) {
        if (liveWorkers <= 1) return false
        retired = true
        liveWorkers--
        active -= stretch
        waiting.addFirst(stretch)
        true
    }

    /** Several workers notice an expired address together. Only the first one fetches a new one. */
    private fun renewed(old: Link): Boolean {
        val fetch = renew ?: return false
        synchronized(renewLock) {
            if (cancelled) return false
            if (source !== old) return true
            if (renewals >= MAX_RENEWALS) return false
            renewals++
            base = fetch()
            source = base
            return true
        }
    }

    // ---- One connection, for servers without resume support -----------------------------

    private fun downloadStream(remote: RemoteFile) {
        map = null
        meta.delete()
        streamTotal = remote.total
        requireSpace(remote.total)
        retrying {
            streamed = 0
            val connection = Http.open(source.url, headers = source.headers, onOpen = ::register)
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
                            if (started.compareAndSet(false, true)) onFirstData()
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
            val link = source
            try {
                return block()
            } catch (e: IOException) {
                checkCancelled()
                val code = (e as? HttpStatusException)?.code
                if (!(code in EXPIRED && renewed(link))) {
                    if (code != null && (code == 403 || (code !in BUSY && code < 500))) throw e
                }
                if (++attempts > MAX_RETRIES) throw e
                pauseBeforeRetry(attempts, e)
            }
        }
    }

    private fun pauseBeforeRetry(attempt: Int, error: Exception) {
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

    companion object {
        const val MAX_CONNECTIONS = 32
        private const val MAX_RETRIES = 6
        private const val MAX_RENEWALS = 3
        private const val MAX_REPLACEMENTS = 40
        private const val MAX_REQUEST = 8L * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024
        private const val STACK_BYTES = 256L * 1024
        private const val FIRST_CONNECTIONS = 8
        private const val TICK_MS = 800L
        private const val SPARE_BYTES = 20L * 1024 * 1024
        private const val CELLS = 40
        private val GONE = setOf(401, 404, 410)
        private val EXPIRED = setOf(401, 403, 404, 410)
        private val BUSY = setOf(403, 408, 429, 500, 502, 503, 504, 509)
    }
}
