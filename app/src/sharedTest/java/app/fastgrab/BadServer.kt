package app.fastgrab

import java.io.BufferedInputStream
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A small HTTP server that can misbehave the way real ones do. */
class BadServer(@Volatile var body: ByteArray) : Closeable {
    @Volatile var ranges = true
    @Volatile var etag: String? = "\"v1\""
    @Volatile var sendLength = true
    @Volatile var disposition: String? = null
    @Volatile var contentType = "application/octet-stream"

    /** Above this many simultaneous replies the server answers with [busyCode]. */
    @Volatile var maxParallel = Int.MAX_VALUE
    @Volatile var busyCode = 503

    /** Cuts the connection after this many bytes, for the next [drops] replies. */
    @Volatile var dropAfter = 100_000
    val drops = AtomicInteger(0)

    /** Limits each connection, in bytes per second. */
    @Volatile var speed = 0L

    /** Every connection after the first few crawls at this many bytes per second. */
    @Volatile var slowSpeed = 0L
    val slowConnections = AtomicInteger(0)

    /** Requests must carry this header, as "name: value". */
    @Volatile var requiredHeader: Pair<String, String>? = null

    /** Paths that only answer when the headers are right, as many video servers do. */
    val guards = java.util.concurrent.ConcurrentHashMap<String, (Map<String, String>) -> Boolean>()

    /** Content types and download names for single paths. */
    val types = java.util.concurrent.ConcurrentHashMap<String, String>()
    val names = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Different files for different paths. */
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    val connections = AtomicInteger(0)

    /** Web pages by path. [pageDelay] makes them slow to answer. */
    val pages = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile var pageDelay = 0L

    /** Answers every request for this path with a redirect. */
    @Volatile var redirect: Pair<String, String>? = null
    @Volatile var expired: String? = null

    val requests = AtomicInteger(0)
    val sentBytes = java.util.concurrent.atomic.AtomicLong(0)
    val peak = AtomicInteger(0)
    private val running = AtomicInteger(0)
    private val server = ServerSocket(0)
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())

    val url: String get() = "http://127.0.0.1:${server.localPort}"

    private val listener: Thread

    init {
        listener = thread(isDaemon = true) {
            try {
                while (true) {
                    val socket = server.accept()
                    sockets += socket
                    thread(isDaemon = true) { runCatching { serve(socket) }; runCatching { socket.close() } }
                }
            } catch (e: SocketException) {
                // Closed by the test.
            }
        }
    }

    private fun serve(socket: Socket) {
        connections.incrementAndGet()
        val slow = slowConnections.getAndUpdate { maxOf(it - 1, 0) } > 0
        val input = BufferedInputStream(socket.getInputStream())
        while (true) {
            val request = readLine(input) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
            }
            requests.incrementAndGet()
            val path = request.split(' ')[1]
            val now = running.incrementAndGet()
            try {
                peak.accumulateAndGet(now, ::maxOf)
                if (!reply(socket, path, headers, now, slow)) return
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private fun reply(socket: Socket, path: String, headers: Map<String, String>, now: Int, slow: Boolean): Boolean {
        val out = socket.getOutputStream()
        fun empty(status: String, extra: String = ""): Boolean {
            out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\n$extra\r\n".toByteArray())
            out.flush()
            return true
        }
        redirect?.let { (from, to) -> if (path == from) return empty("302 Found", "Location: $to\r\n") }
        if (path == expired) return empty("403 Forbidden")
        if (path == "/missing") return empty("404 Not Found")
        if (now > maxParallel) return empty("$busyCode Busy")

        requiredHeader?.let { (name, value) -> if (headers[name.lowercase()] != value) return empty("403 Forbidden") }

        guards[path.substringBefore('?')]?.let { if (!it(headers)) return empty("403 Forbidden") }

        pages[path.substringBefore('?')]?.let { page ->
            Thread.sleep(pageDelay)
            val bytes = page.toByteArray()
            val type = if (path.endsWith(".mpd")) "application/dash+xml" else "text/html; charset=utf-8"
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray() + bytes)
            out.flush()
            return true
        }

        val data = files[path.substringBefore('?')] ?: body
        val tag = etag
        val range = headers["range"]?.takeIf { ranges && (headers["if-range"] == null || headers["if-range"] == tag) }
        var from = 0
        var to = data.size - 1
        if (range != null) {
            val (a, b) = range.removePrefix("bytes=").split('-')
            from = a.toInt()
            to = minOf(b.toIntOrNull() ?: to, to)
            if (from >= data.size) return empty("416 Range Not Satisfiable", "Content-Range: bytes */${data.size}\r\n")
        }
        val head = StringBuilder(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: ${types[path.substringBefore('?')] ?: contentType}\r\n")
        if (range != null) head.append("Content-Range: bytes $from-$to/${data.size}\r\n")
        if (tag != null) head.append("ETag: $tag\r\n")
        (names[path.substringBefore('?')]?.let { "attachment; filename=\"$it\"" } ?: disposition)?.let { head.append("Content-Disposition: $it\r\n") }
        if (sendLength) head.append("Content-Length: ${to - from + 1}\r\n") else head.append("Connection: close\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray())

        val length = to - from + 1
        val drop = length > dropAfter && drops.getAndUpdate { maxOf(it - 1, 0) } > 0
        var sent = 0
        while (sent < length) {
            if (drop && sent >= dropAfter) return false
            val n = minOf(16 * 1024, length - sent)
            out.write(data, from + sent, n)
            sent += n
            sentBytes.addAndGet(n.toLong())
            val limit = if (slow) slowSpeed else speed
            if (limit > 0) Thread.sleep(n * 1000L / limit)
        }
        out.flush()
        return sendLength
    }

    private fun readLine(input: BufferedInputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    override fun close() {
        server.close()
        listener.join(2000)
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }
}
