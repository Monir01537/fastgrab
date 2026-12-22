package app.fastgrab

import android.Manifest
import android.media.MediaExtractor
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
import app.fastgrab.core.Storage
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Mp4Join
import app.fastgrab.engine.Transfer
import java.io.File
import java.net.URL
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
        runCatching { packagedFiles() }.onFailure { Log.i("LIVE", "packaged files: $it") }
        runCatching { largeJoin() }.onFailure { Log.i("LIVE", "large join: $it") }
        runCatching {
            engine.lookup(film)
            var results = ""
            SpeedReport.test(context, engine) { results = it }
            SpeedReport.text(engine, results).lines().forEach { Log.i("LIVE", "| $it") }
        }.onFailure { Log.i("LIVE", "speed test: $it") }
    }

    /** Picture and sound as Google's own packager makes them, the closest public thing to what YouTube sends. */
    private fun packagedFiles() {
        val base = "https://storage.googleapis.com/shaka-demo-assets/angel-one/"
        val names = Regex("<BaseURL>([^<]+)</BaseURL>").findAll(URL(base + "dash.mpd").readText()).map { it.groupValues[1] }.toList()
        Log.i("LIVE", "packaged files: $names")
        val folder = File(context.cacheDir, "packaged").apply { deleteRecursively(); mkdirs() }
        fun fetch(name: String) = File(folder, name.substringAfterLast('/')).apply { writeBytes(URL(base + name).readBytes()) }
        val sound = fetch(names.first { it.endsWith(".mp4") && "audio" in it && "aac" in it })
        for (name in names.filter { it.endsWith(".mp4") && "h264" in it }.take(3)) {
            val picture = fetch(name)
            val before = samples(picture) + samples(sound)
            val result = runCatching { Mp4Join.join(picture, sound, "Test") }
            Log.i("LIVE", "  $name: ${result.exceptionOrNull() ?: "joined"}, frames before $before, after ${samples(picture)}")
        }
    }

    /** How long the last step takes for a video of about 700 MB, the new way and the old way. */
    private fun largeJoin() {
        val folder = File(Storage.folder, ".test").apply { deleteRecursively(); mkdirs() }
        try {
            val short = File(folder, "short.mp4")
            val picture = File(folder, "picture.mp4")
            val sound = File(folder, "sound.m4a")
            val joined = File(folder, "joined.mp4")
            fun run(vararg arguments: String) {
                val process = Downloads.engine.ffmpeg(listOf("-v", "error", "-nostdin", "-y") + arguments)
                val message = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { message }
            }
            run("-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30:duration=20", "-vf", "noise=alls=40:allf=t", "-c:v", "libx264",
                "-preset", "ultrafast", "-g", "150", "-b:v", "6M", "-pix_fmt", "yuv420p", short.path)
            run("-stream_loop", "44", "-i", short.path, "-c", "copy", "-movflags", FRAGMENTS, picture.path)
            run("-f", "lavfi", "-i", "sine=duration=900", "-c:a", "aac", "-movflags", FRAGMENTS, "-frag_duration", "10000000", sound.path)
            val size = "${picture.length() / 1_000_000} MB"
            timed("large join, old way, $size") { run("-i", picture.path, "-i", sound.path, "-map", "0:v", "-map", "1:a", "-c", "copy", joined.path) }
            timed("large join, new way, $size") { Mp4Join.join(picture, sound, "Test") }
            Log.i("LIVE", "  frames old ${samples(joined)}, new ${samples(picture)}")
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun samples(file: File): List<Int> {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        try {
            return (0 until extractor.trackCount).map { track ->
                extractor.selectTrack(track)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var count = 0
                while (extractor.sampleTime >= 0) {
                    count++
                    extractor.advance()
                }
                extractor.unselectTrack(track)
                count
            }
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val FRAGMENTS = "frag_keyframe+empty_moov+default_base_moof+global_sidx"
    }
}
