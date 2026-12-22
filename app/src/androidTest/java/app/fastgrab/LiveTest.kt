package app.fastgrab

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.Kind
import app.fastgrab.core.MediaTransfer
import app.fastgrab.core.Prefs
import app.fastgrab.core.QuickReader
import app.fastgrab.core.SmartMedia
import app.fastgrab.core.SpeedReport
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Transfer
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures lookups and downloads on real sites with freely licensed films. It only writes the
 * numbers to the log, because sites often refuse the computers these tests run on.
 */
@RunWith(AndroidJUnit4::class)
class LiveTest {
    @get:Rule
    val storage: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine get() = Downloads.engine

    private fun <T> timed(name: String, block: () -> T): T? {
        val started = System.nanoTime()
        val result = runCatching(block)
        val seconds = "%.2f s".format((System.nanoTime() - started) / 1e9)
        Log.i("LIVE", "$name: $seconds ${result.exceptionOrNull()?.let { "FAILED ${it.message}" } ?: ""}")
        return result.getOrNull()
    }

    @Test fun measure() {
        timed("quick reader loads") { QuickReader.warm() }
        for (url in listOf("https://www.youtube.com/watch?v=aqz-KE-bpKQ", "https://soundcloud.com/forss/flickermood", "https://soundcloud.com/forss/city-ports")) {
            val info = timed("quick reader $url") { QuickReader.read(url) } ?: continue
            Log.i("LIVE", "  ${info.title}: ${info.durationSeconds} s, " + info.choices.joinToString { "${it.type}${it.resolution}=${it.bytes / 1024}K" } +
                ", good ${Formats.isGood(info)}")
        }
        timed("engine start") { engine.warm(); engine.version() }
        val links = listOf(
            "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "https://archive.org/details/Sintel",
            "https://vimeo.com/1084537", "https://www.dailymotion.com/video/x2hwqn9",
        )
        val working = links.filter { url ->
            val info = timed("lookup $url") { engine.lookup(url) } ?: return@filter false
            Log.i("LIVE", "  ${info.reader} ${info.title}: " + info.choices.joinToString { "${it.type}${it.resolution}=${it.bytes / 1024}K" })
            val plan = Formats.plan(info.formats, Choice.Type.VIDEO, 720)
            Log.i("LIVE", "  direct plan 720: " + plan?.streams?.map { "${it.resolution}/${it.videoCodec}/${it.audioCodec}/${it.bytes / 1024}K" })
            timed("  same link again") { engine.lookup(url) }
            plan != null
        }
        val film = working.firstOrNull() ?: return
        Log.i("LIVE", "speed test with $film")
        val item = DownloadItem(1, Kind.MEDIA, film, "film", Choice.Type.VIDEO, 720)
        fun speed(name: String, make: (File) -> Transfer) {
            val folder = File(context.cacheDir, "live-$name").apply { deleteRecursively() }
            val started = System.nanoTime()
            val result = runCatching { make(folder).run().single() }
            val seconds = (System.nanoTime() - started) / 1e9
            val size = result.getOrNull()?.length() ?: 0
            Log.i("LIVE", "download $name: %.1f MB in %.1f s = %.2f MB/s %s".format(
                size / 1048576.0, seconds, size / 1048576.0 / seconds, result.exceptionOrNull()?.message ?: ""))
            folder.deleteRecursively()
        }
        repeat(2) {
            speed("new engine") { SmartMedia(engine, item, it, Prefs()) }
            speed("old way") { MediaTransfer(engine, item, it, Prefs(connections = 16)) }
        }
        runCatching {
            engine.lookup(film)
            var results = ""
            SpeedReport.test(context, engine) { results = it }
            SpeedReport.text(engine, results).lines().forEach { Log.i("LIVE", "| $it") }
        }.onFailure { Log.i("LIVE", "speed test: $it") }
    }
}
