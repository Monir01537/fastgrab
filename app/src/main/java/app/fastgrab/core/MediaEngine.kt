package app.fastgrab.core

import android.content.Context
import android.util.Log
import app.fastgrab.engine.Formats
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.YtDlpOutput
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

/** Starts, updates and talks to yt-dlp. All calls block, so keep them off the main thread. */
class MediaEngine(private val context: Context, private val settings: Settings) {
    @Volatile private var ready = false

    /** Running jobs hold the read side. An update needs the write side, so it never swaps yt-dlp mid-download. */
    private val inUse = ReentrantReadWriteLock()

    /** Unpacks the engines on first use. That takes a few seconds once, and almost nothing afterwards. */
    @Synchronized
    fun prepare() {
        if (ready) return
        try {
            YoutubeDL.getInstance().init(context)
            FFmpeg.getInstance().init(context)
            Aria2c.getInstance().init(context)
        } catch (e: Exception) {
            Log.e(TAG, "engines failed to start", e)
            throw IOException("The download engine could not start. Free some storage and try again", e)
        }
        ready = true
        Log.i(TAG, "engines ready, yt-dlp ${version()}")
    }

    fun version(): String =
        runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() ?: "built-in"

    /**
     * Sites change often and old versions of yt-dlp stop working, so look for a new one every
     * few days. Returns false when the update could not be fetched.
     */
    fun update(force: Boolean = false): Boolean {
        prepare()
        if (!force && System.currentTimeMillis() < settings.nextEngineCheck) return true
        if (!inUse.writeLock().tryLock()) return false
        try {
            YoutubeDL.getInstance().updateYoutubeDL(context)
            settings.nextEngineCheck = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(3)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "engine update failed", e)
            settings.nextEngineCheck = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)
            return false
        } finally {
            inUse.writeLock().unlock()
        }
    }

    /** Looks up a page and lists what can be downloaded from it. */
    fun analyze(url: String, processId: String): MediaInfo {
        val request = base(url)
            .addOption("--dump-single-json")
            .addOption("--no-warnings")
        val output = run(request, processId) {}
        return try {
            Formats.parse(output)
        } catch (e: org.json.JSONException) {
            throw IOException("The site sent an answer that could not be read", e)
        } catch (e: IllegalStateException) {
            throw IOException(e.message, e)
        }
    }

    fun base(url: String): YoutubeDLRequest = YoutubeDLRequest(url)
        .addOption("--no-playlist")
        .addOption("--playlist-items", "1")
        .addOption("--socket-timeout", "20")
        // Remembers YouTube's player code, which makes the next lookup faster.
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
    }
}
