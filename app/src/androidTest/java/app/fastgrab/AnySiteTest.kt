package app.fastgrab

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Environment
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.fastgrab.core.DownloadItem
import app.fastgrab.core.Downloads
import app.fastgrab.core.State
import java.io.File
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Browses a site that nobody knows, and saves what is on it. */
@RunWith(AndroidJUnit4::class)
class AnySiteTest {
    @get:Rule
    val storage: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val folder get() = File(context.cacheDir, "anysite").apply { mkdirs() }
    private val server = BadServer(ByteArray(10))

    /** What a real site checks: the request comes from its own page, by someone who has visited it. */
    private val fromPage: (Map<String, String>) -> Boolean =
        { it["referer"].orEmpty().startsWith(server.url) && "pass=7" in it["cookie"].orEmpty() }

    @Before fun start() {
        Downloads.items.value.forEach { Downloads.remove(it.id, deleteFile = true) }
        Downloads.engine.prepare()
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

    private fun film() = ffmpeg(
        "-f", "lavfi", "-i", "testsrc2=duration=12:size=640x360:rate=24", "-f", "lavfi", "-i", "sine=duration=12",
        "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", "-movflags", "+faststart", "film.mp4",
    )

    private fun until(what: String, seconds: Int = 60, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ready()) {
            Downloads.items.value.find { it.state == State.FAILED }?.let { throw AssertionError("$what: $it") }
            if (System.currentTimeMillis() > end) {
                photo("failed-${what.take(20).replace(' ', '-')}")
                throw AssertionError("Timed out: $what. ${Downloads.items.value}")
            }
            Thread.sleep(150)
        }
    }

    private fun photo(name: String) {
        Thread.sleep(700)
        val full = instrumentation.uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, full.width / 2, full.height / 2, true)
        val target = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "shots/$name.jpg")
        target.parentFile!!.mkdirs()
        target.outputStream().use { small.copy(Bitmap.Config.ARGB_8888, false).compress(Bitmap.CompressFormat.JPEG, 70, it) }
    }

    private fun webView(): WebView? {
        fun find(view: View): WebView? = when (view) {
            is WebView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        var found: WebView? = null
        instrumentation.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MainActivity>().firstOrNull()?.let { find(it.window.decorView) }
        }
        return found
    }

    /** Types the address on the start page, as a person would, and then goes to [path]. */
    private fun browse(path: String) {
        server.pages["/"] = "<html><title>Start</title><script>document.cookie='pass=7'</script><p>Welcome</p></html>"
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        until("the start page", 20) {
            device.findObject(By.text("Browse"))?.click()
            device.findObject(By.desc("Close browser"))?.click()
            device.wait(Until.hasObject(By.text("Search, website or link")), 1500)
        }
        device.findObject(By.text("Search, website or link")).click()
        Thread.sleep(1200)
        device.executeShellCommand("input text ${server.url}/")
        Thread.sleep(500)
        device.pressEnter()
        assertNotNull("a website must open in the browser", device.wait(Until.findObject(By.desc("Close browser")), 10_000))
        until("the page to be there", 15) { webView() != null }
        val view = webView()!!
        until("the welcome page", 15) { title(view) == "Start" }
        instrumentation.runOnMainSync { view.loadUrl(server.url + path) }
    }

    private fun title(view: WebView): String {
        var title = ""
        instrumentation.runOnMainSync { title = view.title.orEmpty() }
        return title
    }

    private fun save(): DownloadItem {
        val button = device.wait(Until.findObject(By.textStartsWith("Download ")), 40_000)
        if (button == null) photo("failed-sheet")
        assertNotNull("the sheet must offer the video", button)
        Thread.sleep(1500)
        photo("anysite-sheet")
        device.findObject(By.textStartsWith("Download ")).click()
        until("the download to start", 15) { Downloads.items.value.isNotEmpty() }
        until("the download to finish", 120) { Downloads.items.value.first().state == State.DONE }
        return Downloads.items.value.first()
    }

    private fun kinds(file: File): Set<String> {
        val extractor = MediaExtractor().apply { setDataSource(file.path) }
        return (0 until extractor.trackCount).map {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.substringBefore('/')
        }.toSet().also { extractor.release() }
    }

    @Test fun savesTheVideoOfAnUnknownSite() {
        // The address says nothing about a video, and the server refuses requests from elsewhere.
        val film = film().readBytes()
        server.files["/stream"] = film
        server.types["/stream"] = "video/mp4"
        server.guards["/stream"] = fromPage
        server.pages["/tale/7"] = """<html><title>Boats at dawn</title><body><p>A tale</p>
            <video src="/stream?id=5" preload="auto" controls muted width="320"></video></body></html>"""
        browse("/tale/7")
        assertNotNull("the button must notice the video", device.wait(Until.findObject(By.desc("Download this video")), 20_000))
        Thread.sleep(1500)
        photo("anysite-page")
        device.findObject(By.desc("Download this video")).click()
        val done = save()
        assertTrue(done.title, done.title.startsWith("Boats at dawn") && done.title.endsWith(".mp4"))
        assertArrayEquals(film, File(done.path!!).readBytes())
        assertEquals("cookies must not be kept", emptyMap<String, String>(), done.headers)
        assertNotNull("the page must still be there", device.wait(Until.findObject(By.desc("Close browser")), 5_000))
    }

    @Test fun savesAStreamOfAnUnknownSite() {
        film()
        ffmpeg("-i", File(folder, "film.mp4").path, "-c", "copy", "-hls_time", "4", "-hls_playlist_type", "vod",
            "-hls_segment_filename", File(folder, "piece%d.ts").path, "360.m3u8")
        server.files["/hls/main.m3u8"] = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\n360.m3u8\n".toByteArray()
        folder.listFiles()!!.filter { it.extension == "ts" || it.extension == "m3u8" }.forEach { server.files["/hls/${it.name}"] = it.readBytes() }
        server.files.keys.forEach {
            server.guards[it] = fromPage
            server.types[it] = if (it.endsWith(".ts")) "video/mp2t" else "application/vnd.apple.mpegurl"
        }
        // Players of such sites fetch the lists themselves.
        server.pages["/show/1"] = """<html><title>The long night</title><body><p>Player</p><script>
            fetch('/hls/main.m3u8').then(function(r){return r.text()}).then(function(){return fetch('/hls/360.m3u8')})
            </script></body></html>"""
        browse("/show/1")
        assertNotNull("the button must notice the stream", device.wait(Until.findObject(By.desc("Download this video")), 20_000))
        device.findObject(By.desc("Download this video")).click()
        val done = save()
        Log.i("LIVE", "stream saved as ${done.title}, ${done.total} bytes, ${done.duration} s")
        assertEquals("The long night (360p).mp4", done.title)
        assertEquals(setOf("video", "audio"), kinds(File(done.path!!)))
        assertTrue("${done.duration}", done.duration in 11..13)
    }

    @Test fun savesAFileThatNeedsThePage() {
        val file = Random(5).nextBytes(700_000)
        server.files["/get"] = file
        server.names["/get"] = "Report 2026.zip"
        server.types["/get"] = "application/zip"
        server.guards["/get"] = fromPage
        server.pages["/files"] = "<html><title>Files</title><body><a id='x' href='/get?id=9'>Get the report</a></body></html>"
        browse("/files")
        until("the files page", 15) { webView()?.let { title(it) } == "Files" }
        instrumentation.runOnMainSync {}
        webView()!!.let { view -> instrumentation.runOnMainSync { view.evaluateJavascript("document.getElementById('x').click()", null) } }
        assertNotNull("the sheet must know the file", device.wait(Until.findObject(By.text("Report 2026.zip")), 20_000))
        photo("anysite-file")
        // The button of the browser lies behind the sheet, so take the lowest one.
        device.findObjects(By.text("Download")).maxBy { it.visibleBounds.bottom }.click()
        until("the file to arrive", 60) { Downloads.items.value.firstOrNull()?.state == State.DONE }
        assertArrayEquals(file, File(Downloads.items.value.first().path!!).readBytes())
    }

    @Test fun saysWhatToDoWhenThereIsNoVideo() {
        server.pages["/words"] = "<html><title>Words</title><body><p>Only words here.</p></body></html>"
        browse("/words")
        until("the page with words", 15) { webView()?.let { title(it) } == "Words" }
        device.findObject(By.desc("Download")).click()
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("No video found on this page. Start playing")), 40_000))
        photo("anysite-none")
        device.findObject(By.text("Close")).click()
        assertNotNull("the page must still be there", device.wait(Until.findObject(By.desc("Close browser")), 5_000))
    }

    private fun copy(link: String) = instrumentation.runOnMainSync {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", link))
    }

    private fun enter(): Boolean {
        device.pressHome()
        Thread.sleep(1500)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return device.wait(Until.findObject(By.textStartsWith("Download ")), 8_000) != null
    }

    @Test fun copiedLinkIsOfferedOnce() {
        copy("https://youtu.be/aqz-KE-bpKQ?si=a${System.nanoTime()}")
        assertTrue("a new link must be offered", enter())
        device.pressBack()
        assertTrue(device.wait(Until.gone(By.textStartsWith("Download ")), 5_000))
        // Another link was used in between. That made the old one come back before.
        Downloads.settings.usedLink = "https://example.org/other"
        assertTrue("it must not come back", !enter())
        // Something copied while the app is open waits for the next visit.
        copy("https://youtu.be/aqz-KE-bpKQ?si=b${System.nanoTime()}")
        context.startActivity(AddActivity.intent(context, "magnet:?xt=urn:btih:${"A".repeat(40)}&dn=Test").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertNotNull(device.wait(Until.findObject(By.text("Test")), 10_000))
        device.pressBack()
        Thread.sleep(2500)
        assertTrue("no sheet in the middle of a visit", !device.hasObject(By.textStartsWith("Download ")))
        assertTrue("the next visit offers the new link", enter())
        device.pressBack()
    }
}
