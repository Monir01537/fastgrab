package app.fastgrab

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Environment
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.State
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Mp3Maker
import app.fastgrab.engine.Mp4Join
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The last step of a download, from a page with separate picture and sound to a file that plays. */
@RunWith(AndroidJUnit4::class)
class FinishTest {
    @get:Rule
    val storage: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val folder get() = File(context.cacheDir, "finish").apply { mkdirs() }
    private val server = BadServer(ByteArray(10))

    @Before fun start() {
        Downloads.items.value.forEach { Downloads.remove(it.id, deleteFile = true) }
        device.wakeUp()
    }

    @After fun stop() {
        server.close()
        folder.deleteRecursively()
        device.pressHome()
    }

    private fun ffmpeg(vararg arguments: String): File {
        val output = File(folder, arguments.last())
        val process = Downloads.engine.ffmpeg(listOf("-v", "error", "-nostdin", "-y") + arguments.dropLast(1) + output.path)
        val message = process.inputStream.bufferedReader().readText()
        assertEquals(message, 0, process.waitFor())
        return output
    }

    private fun sound(seconds: Int, bitrate: String = "96k"): File {
        ffmpeg("-f", "lavfi", "-i", "aevalsrc=0.3*sin(2*PI*(300+120*sin(t))*t):s=44100:d=30", "-ac", "2", "-c:a", "aac", "-b:a", bitrate, "short.m4a")
        return ffmpeg(
            "-stream_loop", "${seconds / 30 - 1}", "-i", File(folder, "short.m4a").path, "-c", "copy",
            "-movflags", "empty_moov+default_base_moof+global_sidx", "-frag_duration", "10000000", "sound.m4a",
        )
    }

    private fun picture(seconds: Int): File {
        ffmpeg("-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=30", "-c:v", "libx264", "-preset", "veryfast",
            "-bf", "2", "-g", "48", "-pix_fmt", "yuv420p", "short.mp4")
        return ffmpeg(
            "-stream_loop", "${seconds / 30 - 1}", "-i", File(folder, "short.mp4").path, "-c", "copy",
            "-movflags", "frag_keyframe+empty_moov+default_base_moof+global_sidx", "picture.mp4",
        )
    }

    /** A page that offers picture and sound as two files, the way video sites do. */
    private fun page(seconds: Int, picture: File?, sound: File): String {
        picture?.let { server.files["/picture.mp4"] = it.readBytes() }
        server.files["/sound.m4a"] = sound.readBytes()
        val video = if (picture == null) "" else """<AdaptationSet mimeType="video/mp4"><Representation id="v" bandwidth="900000"
            width="640" height="360" codecs="avc1.64001e"><BaseURL>picture.mp4</BaseURL></Representation></AdaptationSet>"""
        server.pages["/film.mpd"] = """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"
            mediaPresentationDuration="PT${seconds}S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011"><Period>$video
            <AdaptationSet mimeType="audio/mp4"><Representation id="a" bandwidth="96000" codecs="mp4a.40.2"
            audioSamplingRate="44100"><BaseURL>sound.m4a</BaseURL></Representation></AdaptationSet></Period></MPD>"""
        return "${server.url}/film.mpd"
    }

    private fun item(id: Long): DownloadItem = Downloads.items.value.first { it.id == id }

    private fun until(what: String, seconds: Int = 90, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ready()) {
            Downloads.items.value.find { it.state == State.FAILED }?.let { throw AssertionError("$what: $it") }
            if (System.currentTimeMillis() > end) throw AssertionError("Timed out: $what. ${Downloads.items.value}")
            Thread.sleep(100)
        }
    }

    private fun finished(id: Long): File {
        until("the download to finish", 240) { item(id).state == State.DONE }
        return File(item(id).path!!)
    }

    private fun report(url: String) = Downloads.engine.traces.of(url).text().also { Log.i("LIVE", "finish:\n$it") }

    private fun tracks(file: File): Map<String, Int> {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        return (0 until extractor.trackCount).associate { track ->
            extractor.selectTrack(track)
            var count = 0
            while (extractor.sampleTime >= 0) {
                count++
                extractor.advance()
            }
            extractor.unselectTrack(track)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)!!.substringBefore('/') to count
        }.also { extractor.release() }
    }

    private fun isPlaying() = device.executeShellCommand("dumpsys media_session")
        .substringAfter("app.fastgrab", "").contains("state=PlaybackState {state=3")

    private fun photo(name: String) {
        Thread.sleep(700)
        val full = instrumentation.uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, full.width / 2, full.height / 2, true)
        val target = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "shots/$name.jpg")
        target.parentFile!!.mkdirs()
        target.outputStream().use { small.copy(Bitmap.Config.ARGB_8888, false).compress(Bitmap.CompressFormat.JPEG, 70, it) }
    }

    @Test fun videoIsJoinedWithoutCopying() {
        val url = page(600, picture(600), sound(600))
        val file = finished(Downloads.addMedia(url, "film", Choice(Choice.Type.VIDEO, 360)))
        val report = report(url)
        assertTrue(report, "joined in place" in report)
        assertTrue(file.name, file.name.endsWith(".mp4"))
        val tracks = tracks(file)
        assertEquals(14_400, tracks["video"])
        assertTrue("$tracks", tracks["audio"]!! in 25_800..25_900)
        assertTrue("${item(Downloads.items.value.first().id).duration}", item(Downloads.items.value.first().id).duration in 598..602)

        // Android's own player and ours both have to like it, also in the middle.
        context.startActivity(PlayerActivity.intent(context, Downloads.items.value.first().id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        until("the video to play", 30) { isPlaying() }
        repeat(9) {
            device.executeShellCommand("input keyevent 90")
            Thread.sleep(300)
        }
        Thread.sleep(3000)
        assertTrue("it must play on after jumping", isPlaying())
        photo("player-joined")
        device.pressBack()
        val system = android.media.MediaPlayer()
        system.setDataSource(file.path)
        system.prepare()
        assertTrue("${system.duration}", system.duration in 598_000..602_000)
        assertEquals(640, system.videoWidth)
        system.release()
    }

    @Test fun musicIsJoinedWithoutCopying() {
        val url = page(120, null, sound(120))
        val file = finished(Downloads.addMedia(url, "song", Choice(Choice.Type.M4A)))
        val report = report(url)
        assertTrue(report, "joined in place" in report)
        assertTrue(file.name, file.name.endsWith(".m4a"))
        assertTrue("${tracks(file)}", tracks(file)["audio"]!! in 5_150..5_190)
    }

    /** What the parts give must be what one long run gives. */
    @Test fun mp3PartsFitTogether() {
        val input = sound(120)
        val sound = Mp4Join.join(input, null, "", evenly = true)!!
        assertTrue(Mp3Maker.canSplit(sound))
        val parts = File(folder, "parts.mp3")
        val maker = Mp3Maker(input, File(folder, "work"), parts, "Song", sound, 4, Downloads.engine::ffmpeg)
        maker.run()
        assertEquals(1f, maker.progress, 0.02f)
        ffmpeg("-i", input.path, "-c:a", "libmp3lame", "-q:a", "2", "-reservoir", "0", "whole.mp3")
        val (a, b) = listOf("parts", "whole").map { ffmpeg("-i", File(folder, "$it.mp3").path, "-f", "s16le", "-ac", "1", "$it.raw").readBytes() }
        assertTrue("${a.size} and ${b.size} bytes", abs(a.size - b.size) < 4096)
        val (first, second) = listOf(a, b).map { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer() }
        val differences = (0 until minOf(first.limit(), second.limit())).map { abs(first[it] - second[it]) }.filter { it > 2 }
        // The AAC decoder fills some sounds with random noise, so a few frames are never quite the same.
        assertTrue("${differences.size} samples differ by up to ${differences.maxOrNull()}",
            differences.size < first.limit() / 100 && differences.all { it < 300 })
    }

    @Test fun mp3CanBeHeardWhileItIsMade() {
        val url = page(7200, null, sound(7200, "48k"))
        context.startActivity(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.SHOW_FILES, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("Finished downloads appear here")), 20_000))
        val id = Downloads.addMedia(url, "A long song", Choice(Choice.Type.MP3))
        val row = device.wait(Until.findObject(By.textContains("Tap to listen now")), 60_000)
        assertNotNull("the row must say so. ${Downloads.items.value}", row)
        row.click()
        until("the sound to play", 30) { isPlaying() }
        assertEquals("still being made", State.RUNNING, item(id).state)
        device.pressBack()
        photo("making-mp3")

        val file = finished(id)
        val report = report(url)
        assertTrue(report, "MP3 made on" in report)
        assertTrue(file.name, file.name.endsWith(".mp3"))
        assertTrue("${item(id).duration}", item(id).duration in 7198..7202)
        // Jumping beyond what is loaded has to go on with the finished file.
        context.startActivity(PlayerActivity.intent(context, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        repeat(12) {
            device.executeShellCommand("input keyevent 90")
            Thread.sleep(200)
        }
        Thread.sleep(4000)
        assertTrue("it must go on with the finished MP3", isPlaying())
        photo("player-mp3")
        device.pressBack()
        device.executeShellCommand("input keyevent 127")
    }
}
