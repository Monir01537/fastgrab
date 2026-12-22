package app.fastgrab

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Environment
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
import app.fastgrab.core.Downloads
import app.fastgrab.core.State
import app.fastgrab.engine.Choice
import app.fastgrab.engine.DirectMedia
import app.fastgrab.engine.Format
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Http
import app.fastgrab.engine.Link
import app.fastgrab.engine.Plan
import app.fastgrab.engine.RateLimiter
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the app the way a person does, and takes pictures of the screens. */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    @get:Rule
    val storage: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.WRITE_EXTERNAL_STORAGE)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val folder get() = File(context.cacheDir, "clips").apply { mkdirs() }
    private val server = BadServer(ByteArray(3_000_000) { it.toByte() })

    @Before fun start() {
        Downloads.items.value.forEach { Downloads.remove(it.id, deleteFile = true) }
        Downloads.engine.prepare()
        device.wakeUp()
    }

    @After fun stop() {
        server.close()
        device.setOrientationNatural()
        device.unfreezeRotation()
        device.pressHome()
    }

    private fun ffmpeg(vararg arguments: String): File {
        val output = File(folder, arguments.last())
        val command = listOf("-hide_banner", "-loglevel", "error", "-nostdin", "-y") + arguments.dropLast(1) + output.path
        val process = Downloads.engine.tool("libffmpeg.so", *command.toTypedArray()).redirectErrorStream(true).start()
        val message = process.inputStream.bufferedReader().readText()
        assertEquals(message, 0, process.waitFor())
        return output
    }

    private fun clip(name: String, source: String, seconds: Int = 12) = ffmpeg(
        "-f", "lavfi", "-i", "$source=duration=$seconds:size=640x360:rate=24", "-f", "lavfi", "-i", "sine=frequency=330:duration=$seconds",
        "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", name,
    )

    private fun download(name: String, file: File): Long {
        server.files["/$name"] = file.readBytes()
        val url = "${server.url}/${name.replace(" ", "%20")}"
        server.files["/${name.replace(" ", "%20")}"] = file.readBytes()
        val id = Downloads.addFile(url, Http.probe(url))
        until("download of $name") { Downloads.items.value.find { it.id == id }?.state == State.DONE }
        return id
    }

    private fun until(what: String, seconds: Int = 90, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!ready()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Timed out: $what. ${Downloads.items.value}")
            Thread.sleep(150)
        }
    }

    private fun picture(name: String) {
        device.waitForIdle(1500)
        Thread.sleep(700)
        val full = instrumentation.uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, full.width / 2, full.height / 2, true)
        val target = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "shots/$name.jpg")
        target.parentFile!!.mkdirs()
        target.outputStream().use { small.copy(Bitmap.Config.ARGB_8888, false).compress(Bitmap.CompressFormat.JPEG, 70, it) }
    }

    private fun open(activity: Intent) = context.startActivity(activity.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun isPlaying() = device.executeShellCommand("dumpsys media_session")
        .substringAfter("app.fastgrab", "").contains("state=PlaybackState {state=3")

    /** The path YouTube videos take: separate picture and sound, fetched together and joined. */
    @Test fun joinsPictureAndSound() {
        val picture = ffmpeg("-f", "lavfi", "-i", "testsrc=duration=5:size=640x360:rate=24", "-c:v", "libx264", "-pix_fmt", "yuv420p", "picture.mp4")
        val sound = ffmpeg("-f", "lavfi", "-i", "sine=duration=5", "-c:a", "aac", "sound.m4a")
        server.files["/v"] = picture.readBytes()
        server.files["/a"] = sound.readBytes()
        val plan = Plan(
            listOf(
                Format(360, hasVideo = true, hasAudio = false, videoCodec = "avc1", link = Link(server.url + "/v")),
                Format(0, hasVideo = false, hasAudio = true, audioCodec = "mp4a.40.2", link = Link(server.url + "/a")),
            ),
        )
        for ((type, expected) in listOf(Choice.Type.VIDEO to "mp4", Choice.Type.M4A to "m4a", Choice.Type.MP3 to "mp3")) {
            val part = if (type == Choice.Type.VIDEO) plan else Plan(plan.streams.drop(1))
            val steps = Formats.finish(part, type)
            assertEquals(expected, steps.extension)
            val work = File(folder, "join-$expected").apply { deleteRecursively() }
            val result = DirectMedia(part, work, 8, RateLimiter(), { null }, finish = { inputs, target ->
                File(target, "out.${steps.extension}").also { Downloads.engine.convert(inputs, steps.arguments, "Title", it) {} }
            }).run().single()
            val details = MediaMetadataRetriever().apply { setDataSource(result.path) }
            val length = details.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
            assertTrue("$expected is $length ms long", length in 4500..5700)
            assertEquals("yes", details.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            if (type == Choice.Type.VIDEO) assertEquals("yes", details.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
        }
    }

    /** Sharing must only slide a sheet over the other app, and lead straight back to it. */
    @Test fun sheetOpensOverAnotherApp() {
        device.executeShellCommand("am start -W -a android.settings.SETTINGS")
        assertTrue(device.wait(Until.hasObject(By.pkg("com.android.settings").depth(0)), 10_000))
        device.executeShellCommand(
            "am start -a android.intent.action.SEND -t text/plain -n app.fastgrab/.AddActivity " +
                "--es android.intent.extra.TEXT ${server.url}/shared.bin",
        )
        val button = device.wait(Until.findObject(By.text("Download")), 20_000)
        assertNotNull("the sheet did not open", button)
        assertTrue("the other app must stay visible", device.hasObject(By.pkg("com.android.settings")) || device.executeShellCommand("dumpsys window windows").contains("com.android.settings"))
        picture("sheet-file")
        button.click()
        until("the shared download") { Downloads.items.value.any { it.title == "shared.bin" && it.state == State.DONE } }
        assertTrue("must return to the other app", device.wait(Until.hasObject(By.pkg("com.android.settings").depth(0)), 10_000))
    }

    /** A page with a player in it. The sheet is ready at once and fills in while the site answers. */
    @Test fun sheetListsTheQualitiesOfAPage() {
        val film = clip("film.mp4", "testsrc", 6)
        for (size in listOf(720, 480, 360, 240)) server.files["/film-$size.mp4"] = film.readBytes()
        server.contentType = "video/mp4"
        server.pages["/watch"] = """<html><head><title>Boats on the river at dawn</title></head><body><video controls>
            <source src="/film-720.mp4" type="video/mp4" res="720" label="720p">
            <source src="/film-480.mp4" type="video/mp4" res="480" label="480p">
            <source src="/film-360.mp4" type="video/mp4" res="360" label="360p">
            <source src="/film-240.mp4" type="video/mp4" res="240" label="240p"></video></body></html>"""
        Downloads.settings.lastChoice = Choice(Choice.Type.VIDEO, 480)
        Downloads.engine.warm()
        server.pageDelay = 1500
        val started = System.currentTimeMillis()
        open(AddActivity.intent(context, "${server.url}/watch"))
        assertNotNull("the sheet did not open", device.wait(Until.findObject(By.text("Download 480p")), 15_000))
        android.util.Log.i("LIVE", "sheet usable after ${System.currentTimeMillis() - started} ms, page answers after 1500 ms")
        picture("sheet-video-loading")
        assertNotNull("the title did not arrive", device.wait(Until.findObject(By.textStartsWith("Boats on the river")), 20_000))
        picture("sheet-video")
        device.findObject(By.text("More formats (1)")).click()
        assertNotNull("the other qualities", device.wait(Until.findObject(By.text("240p")), 5_000))
        device.findObject(By.text("360p")).click()
        device.wait(Until.findObject(By.text("Download 360p")), 5_000).click()
        until("the download") { Downloads.items.value.any { it.state == State.DONE && it.title.startsWith("Boats on the river") } }
        assertEquals(film.length(), Downloads.items.value.first().downloaded)
    }

    /** After eight seconds the person gets to know that it is the site, and what can be done. */
    @Test fun sheetSaysWhenASiteIsSlow() {
        server.pages["/slow"] = "<html><title>Slow</title><p>Nothing.</p></html>"
        server.pageDelay = 11_000
        val started = System.currentTimeMillis()
        open(AddActivity.intent(context, "${server.url}/slow"))
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("This site is slow to answer")), 14_000))
        assertTrue(System.currentTimeMillis() - started > 7_500)
        picture("sheet-slow")
        server.pageDelay = 0
        device.findObject(By.text("Try again")).click()
        assertNotNull(device.wait(Until.findObject(By.text("No video found at this link")), 40_000))
        device.pressBack()
    }

    /** Copy a link, open the app, and the sheet is there. Closing it must not bring it back. */
    @Test fun copiedLinkOpensTheSheet() {
        Downloads.settings.usedLink = null
        instrumentation.runOnMainSync {
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("link", "https://youtu.be/aqz-KE-bpKQ?si=${System.nanoTime()}"))
        }
        open(Intent(context, MainActivity::class.java))
        assertNotNull("the sheet did not open", device.wait(Until.findObject(By.textStartsWith("Download ")), 15_000))
        picture("sheet-copied")
        device.pressBack()
        assertTrue(device.wait(Until.gone(By.textStartsWith("Download ")), 5_000))
        Thread.sleep(1500)
        assertTrue("the sheet came back", !device.hasObject(By.textStartsWith("Download ")))
        assertTrue("the card must be gone", !device.hasObject(By.text("You copied a link")))
    }

    @Test fun speedReportOpens() {
        open(Intent(context, MainActivity::class.java))
        device.wait(Until.findObject(By.desc("Settings")), 15_000).click()
        assertNotNull(device.wait(Until.findObject(By.text("Only on Wi-Fi")), 5_000))
        picture("settings")
        device.wait(Until.findObject(By.text("Open")), 5_000).click()
        val button = device.wait(Until.findObject(By.text("Copy report")), 10_000)
        picture("report")
        assertNotNull("the report did not open", button)
        button.click()
        assertNotNull(device.wait(Until.findObject(By.text("Copied")), 5_000))
        device.pressBack()
    }

    /** Problems are explained in plain words. */
    @Test fun sheetExplainsAPageWithoutVideo() {
        server.pages["/text"] = "<html><title>Only text</title><p>Nothing to see.</p></html>"
        open(AddActivity.intent(context, "${server.url}/text"))
        assertNotNull(device.wait(Until.findObject(By.text("No video found at this link")), 40_000))
        device.pressBack()
    }

    @Test fun playsVideoAndMusic() {
        download("Color bars.mp4", clip("bars.mp4", "smptebars"))
        val video = download("Test card.mp4", clip("card.mp4", "testsrc"))
        val music = download("Quiet tone.mp3", ffmpeg("-f", "lavfi", "-i", "sine=frequency=220:duration=30", "-c:a", "libmp3lame", "tone.mp3"))
        server.files["/A%20large%20file.zip"] = ByteArray(30_000_000)
        server.speed = 60_000
        val slow = "${server.url}/A large file.zip".replace(" ", "%20")
        val active = Downloads.addFile(slow, Http.probe(slow))

        open(Intent(context, MainActivity::class.java))
        assertNotNull(device.wait(Until.findObject(By.text("Recent")), 15_000))
        picture("home")
        device.findObject(By.text("My files")).click()
        assertNotNull(device.wait(Until.findObject(By.text("Test card")), 10_000))
        Thread.sleep(2000)
        picture("files")
        device.findObject(By.text("Downloading")).click()
        assertNotNull(device.wait(Until.findObject(By.textContains("A large file")), 10_000))
        Thread.sleep(1500)
        picture("downloading")
        Downloads.remove(active, deleteFile = true)
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("Nothing is downloading")), 10_000))
        device.findObject(By.text("My files")).click()
        assertNotNull(device.wait(Until.findObject(By.text("Test card")), 10_000))

        device.findObject(By.text("Test card")).click()
        until("the video to play", 30) { isPlaying() }
        Thread.sleep(5000)
        device.click(device.displayWidth / 2, device.displayHeight / 3)
        picture("player-video")
        device.pressBack()
        until("the video to stop", 15) { !isPlaying() }

        open(PlayerActivity.intent(context, music))
        until("the music to play", 30) { isPlaying() }
        until("the screen to be upright", 10) { device.displayHeight > device.displayWidth }
        picture("player-music")
        device.pressHome()
        Thread.sleep(2500)
        assertTrue("music must go on in the background", isPlaying())
        assertEquals(12L, Downloads.items.value.find { it.id == video }!!.duration)
        open(PlayerActivity.intent(context, video))
        until("the video to play instead", 30) { isPlaying() }
        device.pressBack()
    }

    @Test fun browserOffersTheDownload() {
        open(Intent(context, MainActivity::class.java))
        val site = device.wait(Until.findObject(By.text("Vimeo")), 15_000)
        assertNotNull(site)
        site.click()
        assertNotNull(device.wait(Until.findObject(By.desc("Download")), 30_000))
        Thread.sleep(6000)
        picture("browser")
        device.pressBack()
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

    /** A question gets lost when the page changes at that very moment, so ask again. */
    private fun script(code: String): String {
        repeat(5) {
            val done = CountDownLatch(1)
            var answer = ""
            instrumentation.runOnMainSync {
                known!!.evaluateJavascript(code) {
                    answer = it
                    done.countDown()
                }
            }
            if (done.await(3, TimeUnit.SECONDS)) return answer
        }
        throw AssertionError("the page does not answer")
    }

    private var known: WebView? = null

    /** A look at the downloads must not lose the page, the place on it, or the way back. */
    @Test fun pageStaysOpenWhileLookingAtDownloads() {
        val lines = (1..300).joinToString("") { "<p>Line $it</p>" }
        server.pages["/first"] = "<html><title>First</title><body>$lines</body></html>"
        server.pages["/second"] = "<html><title>Second</title><body>$lines</body></html>"
        server.speed = 60_000
        server.files["/A%20large%20file.zip"] = ByteArray(30_000_000)

        open(Intent(context, MainActivity::class.java))
        device.wait(Until.findObject(By.text("Vimeo")), 15_000).click()
        assertNotNull(device.wait(Until.findObject(By.desc("Close browser")), 10_000))
        until("the page", 15) { webView().also { known = it } != null }
        val first = known
        instrumentation.runOnMainSync { first!!.loadUrl("${server.url}/first") }
        until("the first page", 20) { script("document.title") == "\"First\"" }
        instrumentation.runOnMainSync { first!!.loadUrl("${server.url}/second") }
        until("the second page", 20) { script("document.title") == "\"Second\"" }
        script("window.mark = 42; window.scrollTo(0, 1500)")
        until("the page to scroll", 5) { script("window.scrollY > 1000") == "true" }
        val place = script("Math.round(window.scrollY)")
        val asked = server.requests.get()

        val slow = Downloads.addFile("${server.url}/A%20large%20file.zip", Http.probe("${server.url}/A%20large%20file.zip"))
        Thread.sleep(1500)
        picture("browser-menu")
        device.findObject(By.text("Downloading")).click()
        assertNotNull("the download must be listed", device.wait(Until.findObject(By.textContains("A large file")), 10_000))
        device.findObject(By.text("My files")).click()
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("Finished downloads appear here")), 10_000))
        Downloads.remove(slow, deleteFile = true)
        device.findObject(By.text("Browse")).click()
        assertNotNull(device.wait(Until.findObject(By.desc("Close browser")), 10_000))

        until("the page to be back", 10) { webView() != null }
        assertSame("it must be the same page", first, webView())
        assertEquals("42", script("window.mark"))
        assertEquals("the place on the page", place, script("Math.round(window.scrollY)"))
        assertTrue("nothing may be loaded again", server.requests.get() - asked < 60)

        // Back leads from the downloads to the page, and then through the pages before it.
        device.findObject(By.text("Downloading")).click()
        assertNotNull(device.wait(Until.findObject(By.textStartsWith("Nothing is downloading")), 10_000))
        device.pressBack()
        assertNotNull(device.wait(Until.findObject(By.desc("Close browser")), 10_000))
        assertEquals("42", script("window.mark"))

        // Any other address can be typed at the top, and opened with the Go key on the screen or a real Enter key.
        for ((name, go) in listOf<Pair<String, () -> Unit>>(
            "third" to { device.click(device.displayWidth * 92 / 100, device.displayHeight * 897 / 1000) },
            "fourth" to { device.pressEnter() },
        )) {
            server.pages["/$name"] = "<html><title>$name</title><body>$lines</body></html>"
            device.findObject(By.text("127.0.0.1")).click()
            assertNotNull("the address must open for typing", device.wait(Until.findObject(By.desc("Address")), 10_000))
            Thread.sleep(1500)
            // The old address is selected, so this replaces it.
            device.executeShellCommand("input text ${server.url.removePrefix("http://")}/$name")
            Thread.sleep(1000)
            picture("browser-address")
            go()
            Thread.sleep(2000)
            picture("browser-$name")
            assertNotNull("the browser must stay open", device.wait(Until.findObject(By.desc("Close browser")), 10_000))
            assertSame(first, webView())
            until("the $name page", 20) { script("document.title") == "\"$name\"" }
        }
        device.pressBack()
        until("the third page again", 20) { script("document.title") == "\"third\"" }
        device.pressBack()
        until("the second page again", 20) { script("document.title") == "\"Second\"" }

        device.pressBack()
        until("the page before", 20) { script("document.title") == "\"First\"" }
        device.findObject(By.desc("Close browser")).click()
        assertNotNull(device.wait(Until.findObject(By.text("Vimeo")), 10_000))
    }
}
