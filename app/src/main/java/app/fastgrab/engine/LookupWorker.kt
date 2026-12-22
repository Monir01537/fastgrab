package app.fastgrab.engine

import java.io.BufferedWriter
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/** Talks to worker.py, which keeps yt-dlp loaded between lookups. */
class LookupWorker(private val command: () -> ProcessBuilder, private val log: (String) -> Unit = {}) {

    private class Session(val process: Process) {
        val input: BufferedWriter = process.outputStream.bufferedWriter()
        val ready = CompletableFuture<String>()
        val waiting = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()

        fun fail(reason: String) {
            val error = IOException(reason)
            ready.completeExceptionally(error)
            waiting.values.forEach { it.completeExceptionally(error) }
        }
    }

    private val lock = Any()
    private val ids = AtomicInteger()
    private var session: Session? = null
    @Volatile private var lastUse = 0L

    /** Starts the worker ahead of time. Returns at once. */
    fun warm() {
        current()
    }

    /** The yt-dlp version, once the worker is up. */
    fun version(): String = wait(current().ready, START_SECONDS)

    /** Blocks until the answer is there. Returns yt-dlp's info object as JSON. [note] hears how long it took. */
    fun ask(url: String, headers: Map<String, String> = emptyMap(), note: (String) -> Unit = {}): String {
        var retried = false
        while (true) {
            val now = current()
            try {
                if (!now.ready.isDone) {
                    wait(now.ready, START_SECONDS)
                    note("yt-dlp loaded")
                }
                val id = ids.incrementAndGet()
                val sent = JSONObject()
                for ((name, value) in headers) sent.put(name, value)
                val answer = CompletableFuture<JSONObject>()
                now.waiting[id] = answer
                try {
                    synchronized(now.input) {
                        now.input.write(JSONObject().put("id", id).put("url", url).put("headers", sent).toString())
                        now.input.newLine()
                        now.input.flush()
                    }
                    val reply = wait(answer, ANSWER_SECONDS)
                    if (!reply.isNull("error")) throw LookupFailed(reply.optString("error", ""))
                    note(
                        "yt-dlp, ${reply.optString("way", "")} way: ${reply.optDouble("seconds", 0.0)} s in total, " +
                            "Python busy ${reply.optDouble("python", 0.0)} s, JavaScript ${reply.optDouble("javascript", 0.0)} s",
                    )
                    return reply.optJSONObject("info").toString()
                } finally {
                    now.waiting.remove(id)
                    lastUse = System.nanoTime()
                }
            } catch (e: LookupFailed) {
                throw e
            } catch (e: IOException) {
                // Android may have closed the worker to free memory. Start it again once.
                if (retried || now.process.isAlive) throw e
                retried = true
            }
        }
    }

    fun stop() = synchronized(lock) {
        session?.process?.destroy()
        session = null
    }

    private fun current(): Session = synchronized(lock) {
        lastUse = System.nanoTime()
        session?.takeIf { it.process.isAlive }?.let { return it }
        val started = Session(command().start())
        session = started
        Thread({ listen(started) }, "fg-lookup").start()
        Thread({ runCatching { started.process.errorStream.bufferedReader().forEachLine(log) } }, "fg-lookup-log").start()
        started
    }

    private fun listen(session: Session) {
        try {
            session.process.inputStream.bufferedReader().forEachLine { line ->
                val message = JSONObject(line)
                if (!message.isNull("ready")) session.ready.complete(message.optString("ready", ""))
                else session.waiting[message.optInt("id", 0)]?.complete(message)
            }
        } catch (e: Exception) {
            log("lookup worker: $e")
        }
        session.fail("The video engine stopped")
    }

    /** Frees the memory after a while without lookups. Returns true when the worker is no longer running. */
    fun stopIfIdle(minutes: Long): Boolean = synchronized(lock) {
        val now = session ?: return true
        if (now.waiting.isEmpty() && System.nanoTime() - lastUse > TimeUnit.MINUTES.toNanos(minutes)) stop()
        session == null
    }

    private fun <T> wait(future: CompletableFuture<T>, seconds: Long): T = try {
        future.get(seconds, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw IOException(e.cause?.message ?: "The video engine stopped", e)
    } catch (e: TimeoutException) {
        throw IOException("The site took too long to answer", e)
    }

    private companion object {
        const val START_SECONDS = 90L
        const val ANSWER_SECONDS = 90L
    }
}

/** yt-dlp answered, but with an error. The message is its own wording. */
class LookupFailed(message: String) : IOException(message)
