package app.fastgrab.core

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import app.fastgrab.R
import app.fastgrab.engine.Formats
import app.fastgrab.engine.LookupFailed
import app.fastgrab.engine.LookupWorker
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.YtDlpOutput
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

/**
 * Looks up videos and runs the bundled tools: yt-dlp, FFmpeg and aria2.
 * All calls block, so keep them off the main thread.
 */
class MediaEngine(private val context: Context, private val settings: Settings) {
    private class Found(val time: Long, val info: CompletableFuture<MediaInfo>)

    @Volatile private var ready = false
    @Volatile private var sweeping = false

    /** Running jobs hold the read side. An update needs the write side, so it never swaps yt-dlp mid-download. */
    private val inUse = ReentrantReadWriteLock()

    private val base = File(context.noBackupFilesDir, "youtubedl-android")
    private val packages = File(base, "packages")
    private val archive = File(base, "yt-dlp/yt-dlp")
    private val binaries = File(context.applicationInfo.nativeLibraryDir)
    private val worker = LookupWorker(::workerProcess) { Log.i(TAG, it) }

    /** Recent answers. Choosing a quality right after a lookup must not start another one. */
    private val found = object : LinkedHashMap<String, Found>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Found>) = size > 12
    }

    /** Unpacks the engines on first use. That takes a few seconds once, and almost nothing afterwards. */
    @Synchronized
    fun prepare() {
        if (ready) return
        try {
            YoutubeDL.getInstance().init(context)
            FFmpeg.getInstance().init(context)
            Aria2c.getInstance().init(context)
            installBundledVersion()
        } catch (e: Exception) {
            Log.e(TAG, "engines failed to start", e)
            throw IOException("The download engine could not start. Free some storage and try again", e)
        }
        ready = true
        Log.i(TAG, "engines ready, yt-dlp ${version()}")
    }

    /** Every release of the app carries the yt-dlp of that day. Use it when it is newer than ours. */
    @SuppressLint("DiscouragedApi")
    private fun installBundledVersion() {
        val bundled = context.getString(R.string.ytdlp_version)
        val library = context.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE)
        if (bundled.isEmpty() || bundled <= (library.getString("dlpVersion", null) ?: "")) return
        val resource = context.resources.getIdentifier("ytdlp", "raw", context.packageName)
        if (resource == 0) return
        val copy = File(archive.path + ".new")
        context.resources.openRawResource(resource).use { input -> copy.outputStream().use { input.copyTo(it) } }
        if (copy.renameTo(archive)) library.edit().putString("dlpVersion", bundled).apply()
    }

    fun version(): String =
        runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() ?: "built-in"

    val lastLookup: String? get() = worker.last

    /** Gets everything going, so the first lookup finds a warm engine. Safe to call often. */
    fun warm() {
        prepare()
        worker.warm()
        if (sweeping) return
        sweeping = true
        Thread({
            // The loaded engine takes some memory. Give it back when nobody needs it.
            do Thread.sleep(60_000) while (!worker.stopIfIdle(IDLE_MINUTES))
            sweeping = false
        }, "fg-sweep").apply { isDaemon = true }.start()
    }

    /**
     * Sites change often and old versions of yt-dlp stop working, so look for a new one every day.
     * Returns false when the update could not be fetched.
     */
    fun update(force: Boolean = false): Boolean {
        prepare()
        if (!force && System.currentTimeMillis() < settings.nextEngineCheck) return true
        if (!inUse.writeLock().tryLock()) return false
        try {
            val before = version()
            YoutubeDL.getInstance().updateYoutubeDL(context)
            settings.nextEngineCheck = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)
            if (version() != before) {
                worker.stop()
                synchronized(found) { found.clear() }
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "engine update failed", e)
            settings.nextEngineCheck = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)
            return false
        } finally {
            inUse.writeLock().unlock()
        }
    }

    /**
     * Lists what can be downloaded from a page. Two callers asking for the same page share one
     * lookup, and an answer is used again for a while. [fresh] asks for one made just now.
     */
    fun lookup(url: String, fresh: Boolean = false): MediaInfo {
        val now = System.nanoTime()
        var mine = false
        val entry = synchronized(found) {
            val old = found[url]
            val age = if (old == null) Long.MAX_VALUE else TimeUnit.NANOSECONDS.toMinutes(now - old.time)
            if (old != null && !old.info.isCompletedExceptionally && age < (if (fresh) 1 else KEEP_MINUTES)) {
                old
            } else {
                mine = true
                Found(now, CompletableFuture()).also { found[url] = it }
            }
        }
        if (mine) {
            try {
                entry.info.complete(ask(url))
            } catch (e: Throwable) {
                entry.info.completeExceptionally(e)
                synchronized(found) { found.remove(url, entry) }
            }
        }
        return try {
            entry.info.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun ask(url: String): MediaInfo {
        warm()
        val answer = try {
            worker.ask(url)
        } catch (e: LookupFailed) {
            Log.w(TAG, "lookup failed: ${e.message?.take(500)}")
            // The site may have changed. A newer engine often fixes that, so try once more with one.
            val before = version()
            if (YtDlpOutput.isFinal(e.message) || !update(force = true) || version() == before) {
                throw IOException(YtDlpOutput.explain(e.message), e)
            }
            try {
                worker.ask(url)
            } catch (again: LookupFailed) {
                throw IOException(YtDlpOutput.explain(again.message), again)
            }
        }
        return try {
            Formats.parse(answer)
        } catch (e: org.json.JSONException) {
            throw IOException("The site sent an answer that could not be read", e)
        } catch (e: IllegalStateException) {
            throw IOException(e.message, e)
        }
    }

    private fun workerProcess(): ProcessBuilder {
        val script = File(context.filesDir, "worker.py")
        val text = context.resources.openRawResource(R.raw.worker).use { it.readBytes() }
        if (!script.isFile || !script.readBytes().contentEquals(text)) script.writeBytes(text)
        return tool(
            "libpython.so", "-u", script.path, archive.path, File(context.noBackupFilesDir, "yt-dlp-code").path,
            File(context.cacheDir, "yt-dlp").path, File(binaries, "libqjs.so").path,
        )
    }

    /** A bundled program with the surroundings it expects. */
    fun tool(name: String, vararg arguments: String): ProcessBuilder {
        val python = File(packages, "python/usr")
        return ProcessBuilder(listOf(File(binaries, name).path) + arguments).apply {
            environment()["LD_LIBRARY_PATH"] =
                listOf("python", "ffmpeg", "aria2c").joinToString(":") { File(packages, "$it/usr/lib").path }
            environment()["SSL_CERT_FILE"] = certificates.path
            environment()["PATH"] = System.getenv("PATH") + ":" + binaries.path
            environment()["PYTHONHOME"] = python.path
            environment()["HOME"] = python.path
            environment()["TMPDIR"] = context.cacheDir.path
        }
    }

    val certificates: File get() = File(packages, "python/usr/etc/tls/cert.pem")

    /** Joins picture and sound, or turns a video into music. [started] gets the process, so it can be stopped. */
    fun convert(inputs: List<File>, arguments: List<String>, title: String, output: File, started: (Process) -> Unit) {
        prepare()
        val command = listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-y") +
            inputs.flatMap { listOf("-i", it.path) } + arguments + listOf("-metadata", "title=$title", output.path)
        val process = tool("libffmpeg.so", *command.toTypedArray()).redirectErrorStream(true).start()
        started(process)
        val message = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0 || !output.isFile) {
            output.delete()
            Log.w(TAG, "ffmpeg: ${message.takeLast(1000)}")
            throw IOException("The video could not be put together")
        }
    }

    // ---- yt-dlp as a program of its own, for sites that send a video in small fragments --

    fun request(url: String): YoutubeDLRequest = YoutubeDLRequest(url)
        .addOption("--no-playlist")
        .addOption("--playlist-items", "1")
        .addOption("--socket-timeout", "20")
        .addOption("--cache-dir", File(context.cacheDir, "yt-dlp").path)

    fun run(request: YoutubeDLRequest, processId: String, onLine: (String) -> Unit): String {
        prepare()
        return inUse.read {
            try {
                YoutubeDL.getInstance().execute(request, processId, false) { _, _, line -> onLine(line) }.out
            } catch (e: InterruptedException) {
                throw IOException("Interrupted", e)
            } catch (e: YoutubeDL.CanceledException) {
                throw IOException("Cancelled", e)
            } catch (e: Exception) {
                Log.w(TAG, "yt-dlp: ${e.message?.takeLast(1500)}")
                throw IOException(YtDlpOutput.explain(e.message), e)
            }
        }
    }

    fun stop(processId: String): Boolean = YoutubeDL.getInstance().destroyProcessById(processId)

    companion object {
        const val TAG = "FastGrab"
        private const val IDLE_MINUTES = 5L
        /** Video addresses stay valid for hours, but not forever. */
        private const val KEEP_MINUTES = 90L
    }
}
