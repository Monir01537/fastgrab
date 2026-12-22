package app.fastgrab

import android.Manifest
import android.content.Intent
import android.os.Environment
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.State
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Http
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.sin
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on a real Android 10 system and uses all three engines from start to finish. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    @get:Rule
    val storage: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val data = Random(3).nextBytes(9_000_000)
    private val server = BadServer(data)
    private lateinit var screen: ActivityScenario<MainActivity>

    @Before fun open() {
        screen = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun close() {
        Downloads.items.value.forEach { Downloads.remove(it.id, deleteFile = true) }
        screen.close()
        server.close()
    }

    @Test fun plainFile() {
        val url = "${server.url}/plain.bin"
        val done = finish(Downloads.addFile(url, Http.probe(url)))
        assertArrayEquals(data, File(done.path!!).readBytes())
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        assertEquals(File(downloads, "FastGrab"), File(done.path!!).parentFile)
    }

    @Test fun pauseAndContinue() {
        server.speed = 400_000
        val url = "${server.url}/paused.bin"
        val id = Downloads.addFile(url, Http.probe(url))
        waitFor(id) { (Downloads.live.value[id]?.progress?.downloaded ?: 0) > 1_000_000 }
        Downloads.pause(id)
        Thread.sleep(1500)
        assertEquals(State.PAUSED, item(id)?.state)
        server.speed = 0
        Downloads.resume(id)
        assertArrayEquals(data, File(finish(id).path!!).readBytes())
    }

    @Test fun sharedLinkStartsADownload() {
        val share = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "Look at this ${server.url}/shared.bin")
        screen.close()
        screen = ActivityScenario.launch(share)
        val end = System.currentTimeMillis() + 60_000
        while (Downloads.items.value.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(200)
        assertArrayEquals(data, File(finish(Downloads.items.value.first().id).path!!).readBytes())
    }

    @Test fun videoEngineFindsAndDownloads() {
        server.contentType = "video/mp4"
        val url = "${server.url}/clip.mp4"
        val info = Downloads.engine.analyze(url, "test")
        val done = finish(Downloads.addMedia(url, info, info.choices.first()))
        assertArrayEquals(data, File(done.path!!).readBytes())
    }

    @Test fun soundIsConvertedToMp3() {
        server.body = tone()
        server.contentType = "audio/wav"
        val url = "${server.url}/tone.wav"
        val info = Downloads.engine.analyze(url, "test")
        val done = finish(Downloads.addMedia(url, info, Choice(Choice.Type.MP3)))
        assertTrue(done.path!!, done.path!!.endsWith(".mp3"))
        assertTrue(File(done.path!!).length() > 5_000)
    }

    @Test fun torrentFile() {
        val torrent = File(context.filesDir, "torrents/test.torrent")
        torrent.parentFile!!.mkdirs()
        torrent.writeBytes(torrentOf("seeded.bin", "${server.url}/seeded.bin"))
        val done = finish(Downloads.addTorrent(torrent.path, "seeded"))
        assertArrayEquals(data, File(done.path!!).readBytes())
        assertTrue("the copy must be removed", !torrent.exists())
    }

    private fun item(id: Long): DownloadItem? = Downloads.items.value.find { it.id == id }

    private fun waitFor(id: Long, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + 180_000
        while (!ready()) {
            val now = item(id)
            if (now?.state == State.FAILED) throw AssertionError("Download failed: ${now.error}")
            if (System.currentTimeMillis() > end) throw AssertionError("Timed out: $now")
            Thread.sleep(200)
        }
    }

    private fun finish(id: Long): DownloadItem {
        waitFor(id) { item(id)?.state == State.DONE }
        return item(id)!!
    }

    /** Two seconds of a 440 Hz tone as a WAV file. */
    private fun tone(): ByteArray {
        val rate = 44_100
        val samples = rate * 2
        val wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
        wav.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { wav.putShort((sin(it * 2 * Math.PI * 440 / rate) * 12_000).toInt().toShort()) }
        return wav.array()
    }

    /** A torrent that also names a web address, so the test needs no other peers. */
    private fun torrentOf(name: String, webSeed: String): ByteArray {
        val pieceLength = 256 * 1024
        val hashes = ByteArrayOutputStream()
        for (start in data.indices step pieceLength) {
            val length = minOf(pieceLength, data.size - start)
            hashes.write(MessageDigest.getInstance("SHA-1").apply { update(data, start, length) }.digest())
        }
        val out = ByteArrayOutputStream()
        fun raw(text: String) = out.write(text.toByteArray())
        fun text(value: String) = raw("${value.toByteArray().size}:$value")
        raw("d"); text("info")
        raw("d"); text("length"); raw("i${data.size}e")
        text("name"); text(name)
        text("piece length"); raw("i${pieceLength}e")
        text("pieces"); raw("${hashes.size()}:"); out.write(hashes.toByteArray())
        raw("e"); text("url-list"); text(webSeed); raw("e")
        return out.toByteArray()
    }
}
