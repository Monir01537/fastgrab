package app.fastgrab.core

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import app.fastgrab.R
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Http
import app.fastgrab.engine.Link
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.engine.LookupFailed
import app.fastgrab.engine.LookupWorker
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.Mp3Maker
import app.fastgrab.engine.Race
import app.fastgrab.engine.RemoteFile
import app.fastgrab.engine.Runner
import app.fastgrab.engine.Trace
import app.fastgrab.engine.Traces
import app.fastgrab.engine.YtDlpOutput
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

/**
 * Looks up videos and runs the bundled tools: yt-dlp, FFmpeg and aria2.
 * All calls block, so keep them off the main thread.
 */
class MediaEngine(private val context: Context, private val settings: Settings) {
    private class Found(val time: Long, val info: CompletableFuture<MediaInfo>) {
        fun reader(): String? = runCatching { info.getNow(null)?.reader }.getOrNull()
    }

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

    /** When each step of the latest links happened, for the speed report. */
    val traces = Traces()

    /** What servers said about files a moment ago, by address. */
    private val remotes = ConcurrentHashMap<String, Pair<Long, RemoteFile>>()

    /** What web pages sent along for an address. */
    private val pageHeaders = ConcurrentHashMap<String, Map<String, String>>()

    fun rememberHeaders(url: String, headers: Map<String, String>) {
        if (pageHeaders.size > 200) pageHeaders.clear()
        if (headers.isEmpty()) pageHeaders.remove(url) else pageHeaders[url] = headers
    }

    /** Links that a site only gave to someone who is signed in. */
    private val signedIn: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun usedSignIn(url: String) = url in signedIn

    /** Takes an answer that was found without asking the site again. */
    fun offer(url: String, info: MediaInfo) {
        synchronized(found) { found[url] = Found(System.nanoTime(), CompletableFuture.completedFuture(info)) }
        if (Formats.isGood(info)) latest = info
    }

    /** The latest answer that can be downloaded directly, for the speed test. */
    @Volatile var latest: MediaInfo? = null
        private set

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
     * lookup, and an answer is used again for a while. [fresh] asks for one made just now, and
     * [notBy] skips the method that gave an answer which did not work.
     */
    fun lookup(url: String, fresh: Boolean = false, notBy: String? = null): MediaInfo {
        val now = System.nanoTime()
        var mine = false
        val entry = synchronized(found) {
            val old = found[url]
            val age = if (old == null) Long.MAX_VALUE else TimeUnit.NANOSECONDS.toMinutes(now - old.time)
            val rejected = notBy != null && old?.info?.isDone == true && old.reader() == notBy
            if (old != null && !old.info.isCompletedExceptionally && !rejected && age < (if (fresh) 1 else KEEP_MINUTES)) {
                old
            } else {
                mine = true
                Found(now, CompletableFuture()).also { found[url] = it }
            }
        }
        if (mine) {
            try {
                entry.info.complete(ask(url, notBy).also { if (Formats.isGood(it)) latest = it })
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

    /** Starts a lookup before anyone asks for its result. */
    fun prefetch(url: String) {
        Thread({ runCatching { lookup(url) } }, "fg-prefetch").start()
    }

    /** Drops what is known about a link, so the next lookup starts from the beginning. */
    fun forget(url: String) {
        synchronized(found) { found.remove(url) }
    }

    val busy: Boolean get() = synchronized(found) { found.values.any { !it.info.isDone } }

    private fun ask(url: String, notBy: String?): MediaInfo {
        val trace = traces.of(url)
        val runners = ArrayList<Runner<MediaInfo>>()
        if (notBy != QuickReader.NAME && QuickReader.canRead(url)) {
            runners += Runner(QuickReader.NAME, isGood = { QuickReader.isComplete(url, it) }) {
                val started = System.nanoTime()
                QuickReader.read(url).also { settings.noteQuickLookup((System.nanoTime() - started) / 1_000_000) }
            }
        }
        // The backup starts Python, which slows a small phone down. Give the quick reader a fair chance first.
        val backupAfter = if (runners.isEmpty()) 0L else (settings.quickLookupMs * 2).coerceIn(1500, 5000)
        runners += Runner("yt-dlp", backupAfter) { askYtDlp(url, trace) }
        return Race.run(runners) {
            trace.mark(it)
            Log.i(TAG, "lookup: $it")
        }
    }

    /**
     * Opens connections to the servers of a choice while the person is still looking at the list.
     * The download can then use them at once.
     */
    fun prepareDownload(info: MediaInfo, choice: Choice) {
        val streams = Formats.plan(info.formats, choice.type, choice.resolution)?.streams ?: return
        for (link in streams.mapNotNull { it.link }) {
            if (known(link) != null) continue
            Thread({
                runCatching {
                    val remote = Http.probe(link.url, link.headers)
                    remotes[link.url] = System.nanoTime() to remote
                    // One connection is open now. A few more save the download its slowest second.
                    repeat(EARLY_CONNECTIONS) {
                        Thread({ runCatching { Http.probe(remote.url, link.headers) } }, "fg-early").start()
                    }
                }
            }, "fg-early").start()
        }
    }

    fun known(link: Link): RemoteFile? =
        remotes[link.url]?.takeIf { System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(10) }?.second

    private fun askYtDlp(url: String, trace: Trace): MediaInfo {
        warm()
        val headers = pageHeaders[url].orEmpty()
        val cookies = headers.filterKeys { it.equals("Cookie", ignoreCase = true) }
        // Sites that yt-dlp knows get along best without anything extra. The person's own sign-in is only used
        // when the site insists on it.
        val known = Links.kindOf(url) == LinkKind.MEDIA
        val answer = try {
            try {
                worker.ask(url, if (known) emptyMap() else headers, trace::mark)
            } catch (e: LookupFailed) {
                if (!known || cookies.isEmpty() || !YtDlpOutput.needsAccount(e.message)) throw e
                trace.mark("the site wants an account, trying with the sign-in from the browser")
                worker.ask(url, cookies, trace::mark).also { signedIn += url }
            }
        } catch (e: LookupFailed) {
            Log.w(TAG, "lookup failed: ${e.message?.take(500)}")
            // The site may have changed. A newer engine often fixes that, so try once more with one.
            val before = version()
            if (YtDlpOutput.isFinal(e.message) || !update(force = true) || version() == before) {
                throw IOException(YtDlpOutput.explain(e.message), e)
            }
            trace.mark("yt-dlp updated, trying again")
            try {
                worker.ask(url, if (!known) headers else if (url in signedIn) cookies else emptyMap(), trace::mark)
            } catch (again: LookupFailed) {
                throw IOException(YtDlpOutput.explain(again.message), again)
            }
        }
        return try {
            Formats.parse(answer).copy(reader = "yt-dlp")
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

    val privateFolder: File get() = context.cacheDir

    val certificates: File get() = File(packages, "python/usr/etc/tls/cert.pem")

    /** Starts FFmpeg a little below normal priority, so the screens stay smooth. */
    fun ffmpeg(arguments: List<String>): Process {
        prepare()
        // A program inherits the priority of the thread that starts it.
        android.os.Process.setThreadPriority(5)
        return try {
            tool("libffmpeg.so", *arguments.toTypedArray()).redirectErrorStream(true).start()
        } finally {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        }
    }

    /**
     * Joins picture and sound, or turns a video into music. [started] gets the process, so it can be
     * stopped, and [progress] hears how many seconds of the result are done.
     */
    fun convert(
        inputs: List<File>, arguments: List<String>, title: String, output: File,
        progress: (Double) -> Unit = {}, started: (Process) -> Unit,
    ) {
        val process = ffmpeg(
            listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-nostats", "-progress", "pipe:1", "-y") +
                inputs.flatMap { listOf("-i", it.path) } + arguments + listOf("-metadata", "title=$title", output.path),
        )
        started(process)
        val message = StringBuilder()
        process.inputStream.bufferedReader().forEachLine { line ->
            val time = Mp3Maker.progressMicros(line)
            if (time != null) progress(time / 1e6) else if (!Mp3Maker.isProgress(line)) message.appendLine(line)
        }
        if (process.waitFor() != 0 || !output.isFile) {
            output.delete()
            Log.w(TAG, "ffmpeg: ${message.toString().takeLast(1000)}")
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
        private const val EARLY_CONNECTIONS = 5
        /** Video addresses stay valid for hours, but not forever. */
        private const val KEEP_MINUTES = 90L
    }
}
