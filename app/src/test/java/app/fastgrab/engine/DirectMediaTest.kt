package app.fastgrab.engine

import app.fastgrab.BadServer
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DirectMediaTest {
    private val dir: File = Files.createTempDirectory("fg").toFile()
    private val picture = Random(1).nextBytes(9_000_000)
    private val sound = Random(2).nextBytes(1_500_000)
    private val server = BadServer(picture).apply { files["/v"] = picture; files["/a"] = sound }

    @After fun tearDown() {
        server.close()
        dir.deleteRecursively()
    }

    private fun plan(video: String = "/v", audio: String = "/a") = Plan(
        listOf(
            Format(720, hasVideo = true, hasAudio = false, bytes = 9_000_000, link = Link(server.url + video)),
            Format(0, hasVideo = false, hasAudio = true, bytes = 1_500_000, link = Link(server.url + audio)),
        ),
    )

    private fun media(plan: Plan = plan(), renew: () -> Plan? = { null }) = DirectMedia(
        plan, dir, 8, RateLimiter(), renew,
        finish = { inputs, folder -> File(folder, "joined").apply { writeBytes(inputs[0].readBytes() + inputs[1].readBytes()) } },
        retryDelayMs = 20,
    )

    @Test fun fetchesPictureAndSoundTogether() {
        server.speed = 2_000_000
        val media = media()
        assertArrayEquals(picture + sound, media.run().single().readBytes())
        assertEquals(10_500_000L, media.progress().downloaded)
        assertEquals(10_500_000L, media.progress().total)
        assertTrue(media.progress().cells!!.all { it > 0.99f })
    }

    @Test fun continuesAfterAPause() {
        server.speed = 500_000
        val first = media()
        var error: Throwable? = null
        val runner = thread { try { first.run() } catch (e: Throwable) { error = e } }
        while (first.progress().downloaded < 5_000_000) Thread.sleep(10)
        first.cancel()
        runner.join(5000)
        assertFalse(runner.isAlive)
        assertTrue("$error", error is TransferCancelled)
        server.speed = 8_000_000
        val before = server.sentBytes.get()
        assertArrayEquals(picture + sound, media().run().single().readBytes())
        assertTrue("fetched ${server.sentBytes.get() - before} bytes again", server.sentBytes.get() - before < 7_500_000)
    }

    @Test fun usesFreshAddresses() {
        server.expired = "/old"
        server.files["/old"] = picture
        assertArrayEquals(picture + sound, media(plan(video = "/old")) { plan() }.run().single().readBytes())
    }

    @Test fun oneMissingPartStopsTheOther() {
        server.speed = 200_000
        val started = System.nanoTime()
        try {
            media(plan(audio = "/missing")).run()
            fail("expected an error")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.code)
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("no longer available"))
        }
        assertTrue(System.nanoTime() - started < 3_000_000_000)
    }
}
