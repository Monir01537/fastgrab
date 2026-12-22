package app.fastgrab.engine

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures how fast a file arrives with a given number of connections. It downloads for a few
 * seconds and throws the data away, or writes it to [saveTo] to see whether storage is the brake.
 */
class SpeedProbe(
    private val link: Link,
    private val total: Long,
    private val connections: Int,
    private val requestBytes: Long,
    private val saveTo: File? = null,
) {
    /** Bytes per second. The first moments are left out, because connections need time to get going. */
    fun run(seconds: Double = 5.0, warmUp: Double = 1.5): Double {
        val received = AtomicLong()
        val open = Collections.synchronizedSet(HashSet<HttpURLConnection>())
        val begin = System.nanoTime()
        val end = begin + ((seconds + warmUp) * 1e9).toLong()
        val threads = List(connections) { index ->
            Thread({ runCatching { pull(index, received, open, end) } }, "fg-probe").apply { start() }
        }
        Thread.sleep((warmUp * 1000).toLong())
        val atStart = received.get()
        val from = System.nanoTime()
        while (System.nanoTime() < end && threads.any { it.isAlive }) Thread.sleep(50)
        val speed = (received.get() - atStart) / ((System.nanoTime() - from) / 1e9)
        synchronized(open) { open.toList() }.forEach { runCatching { it.disconnect() } }
        threads.forEach { it.join(3000) }
        saveTo?.delete()
        return speed
    }

    private fun pull(index: Int, received: AtomicLong, open: MutableSet<HttpURLConnection>, end: Long) {
        val buffer = ByteArray(64 * 1024)
        var from = total / connections * index
        val file = saveTo?.let { RandomAccessFile(it, "rw") }
        file.use {
            while (System.nanoTime() < end) {
                val to = minOf(from + requestBytes, total)
                val connection = Http.open(link.url, "bytes=$from-${to - 1}", headers = link.headers) { open += it }
                if (connection.responseCode != 206) return
                file?.seek(from)
                connection.inputStream.use { input ->
                    while (System.nanoTime() < end) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        file?.write(buffer, 0, read)
                        received.addAndGet(read.toLong())
                    }
                }
                open -= connection
                from = if (to >= total) 0 else to
            }
        }
    }
}
