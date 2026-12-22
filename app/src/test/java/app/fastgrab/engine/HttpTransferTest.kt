package app.fastgrab.engine

import app.fastgrab.BadServer
import java.io.File
import java.io.IOException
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

class HttpTransferTest {
    private val dir: File = Files.createTempDirectory("fg").toFile()
    private val data = Random(7).nextBytes(20 * 1024 * 1024 + 12_345)
    private val server = BadServer(data)

    @After fun tearDown() {
        server.close()
        dir.deleteRecursively()
    }

    private fun transfer(path: String = "/file.bin", connections: Int = 8, limit: Long = 0) =
        HttpTransfer(Link(server.url + path), dir, connections, RateLimiter(limit), retryDelayMs = 20)

    private fun check(files: List<File>, expected: ByteArray = data) {
        assertEquals(1, files.size)
        assertArrayEquals(expected, files[0].readBytes())
        assertEquals("only the finished file may remain", 1, dir.listFiles()!!.size)
    }

    @Test fun downloadsOverSeveralConnections() {
        server.speed = 4_000_000
        val t = transfer()
        val files = t.run()
        check(files)
        assertEquals("file.bin", files[0].name)
        assertTrue("used ${server.peak.get()} connections", server.peak.get() >= 6)
        assertTrue(t.progress().cells!!.all { it == 1f })
    }

    @Test fun slowConnectionsDoNotHoldUpTheEnd() {
        server.speed = 4_000_000
        server.slowSpeed = 60_000
        server.slowConnections.set(3)
        val started = System.nanoTime()
        check(transfer().run())
        val seconds = (System.nanoTime() - started) / 1e9
        // Left alone, one slow connection would need over 40 seconds for its share.
        assertTrue("took $seconds s", seconds < 8)
    }

    @Test fun replacesAStuckConnection() {
        server.speed = 3_000_000
        server.slowSpeed = 2_000 // Eight seconds for every 16 KB.
        server.slowConnections.set(2)
        val started = System.nanoTime()
        check(transfer(connections = 4).run())
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("took $seconds s", seconds < 9)
    }

    @Test fun addsConnectionsWhenTheServerLimitsEachOne() {
        server.speed = 400_000
        val t = transfer(connections = 32)
        val started = System.nanoTime()
        check(t.run())
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("used ${t.used}", t.used >= 16)
        assertTrue("took $seconds s", seconds < 5.5) // Eight connections alone need 6.6 seconds.
    }

    @Test fun startsWithoutAskingTwice() {
        val known = Http.probe(server.url + "/file.bin")
        val before = server.requests.get()
        val started = java.util.concurrent.atomic.AtomicInteger()
        val t = HttpTransfer(Link(server.url + "/file.bin"), dir, 1, RateLimiter(), known = known, onFirstData = { started.incrementAndGet() })
        check(t.run())
        assertEquals("three requests of up to 8 MB each", 3, server.requests.get() - before)
        assertEquals(1, started.get())
    }

    @Test fun outdatedKnowledgeIsCorrected() {
        val known = Http.probe(server.url + "/file.bin")
        val other = Random(11).nextBytes(9_000_000)
        server.body = other
        server.etag = "\"v2\""
        check(HttpTransfer(Link(server.url + "/file.bin"), dir, 4, RateLimiter(), known = known).run(), other)
    }

    @Test fun measuresSpeedWithoutKeepingAnything() {
        server.speed = 500_000
        val link = Link(server.url + "/file.bin")
        val four = SpeedProbe(link, data.size.toLong(), 4, 1_000_000).run(seconds = 1.5, warmUp = 0.5)
        val twelve = SpeedProbe(link, data.size.toLong(), 12, 1_000_000, File(dir, "probe")).run(seconds = 1.5, warmUp = 0.5)
        assertTrue("$four", four in 1_200_000.0..2_400_000.0)
        assertTrue("$twelve", twelve > four * 2)
        assertTrue("nothing may stay behind", dir.listFiles()!!.isEmpty())
    }

    @Test fun reusesConnections() {
        server.speed = 6_000_000
        check(transfer(connections = 8).run())
        assertTrue("opened ${server.connections.get()} connections", server.connections.get() <= 24)
    }

    @Test fun sendsTheHeadersTheSiteNeeds() {
        server.requiredHeader = "X-Site" to "yes"
        check(HttpTransfer(Link(server.url + "/file.bin", mapOf("X-Site" to "yes")), dir, 4, RateLimiter()).run())
    }

    @Test fun getsANewAddressWhenTheOldOneExpires() {
        server.speed = 2_000_000
        val renewals = java.util.concurrent.atomic.AtomicInteger()
        val t = HttpTransfer(
            Link(server.url + "/old"), dir, 8, RateLimiter(), saveAs = "video", retryDelayMs = 20,
            renew = { renewals.incrementAndGet(); Link(server.url + "/new") },
        )
        thread {
            while (t.progress().downloaded < 6_000_000) Thread.sleep(5)
            server.etag = "\"other server\""
            server.expired = "/old"
        }
        val files = t.run()
        check(files)
        assertEquals("video", files[0].name)
        assertEquals("all connections share one new address", 1, renewals.get())
        assertTrue("sent ${server.sentBytes.get()}", server.sentBytes.get() < data.size * 1.2)
    }

    @Test fun survivesDroppedConnections() {
        server.drops.set(25)
        check(transfer().run())
        assertEquals(0, server.drops.get())
    }

    @Test fun usesFewerConnectionsWhenServerIsBusy() {
        for (code in listOf(503, 429, 403)) {
            server.maxParallel = 2
            server.busyCode = code
            server.speed = 20_000_000
            val files = transfer().run()
            check(files)
            files[0].delete()
        }
    }

    @Test fun pausesAndContinuesWithoutStartingOver() {
        server.speed = 1_500_000
        val first = transfer()
        var error: Throwable? = null
        val runner = thread { try { first.run() } catch (e: Throwable) { error = e } }
        while (first.progress().downloaded < 6_000_000) Thread.sleep(10)
        val asked = System.nanoTime()
        first.cancel()
        runner.join(5000)
        assertFalse("still running after pause", runner.isAlive)
        assertTrue("pause took too long", System.nanoTime() - asked < 2_000_000_000)
        assertTrue("$error", error is TransferCancelled)

        server.speed = 8_000_000
        val before = server.sentBytes.get()
        val second = transfer()
        check(second.run())
        val again = server.sentBytes.get() - before
        assertTrue("fetched $again bytes again", again <= data.size - 6_000_000 + 1_000_000)
    }

    @Test fun startsOverWhenTheFileChanged() {
        server.speed = 1_500_000
        val first = transfer()
        val runner = thread { runCatching { first.run() } }
        while (first.progress().downloaded < 5_000_000) Thread.sleep(10)
        first.cancel()
        runner.join(5000)
        val other = Random(8).nextBytes(data.size)
        server.body = other
        server.etag = "\"v2\""
        server.speed = 0
        check(transfer().run(), other)
    }

    @Test fun startsOverWhenTheFileChangesHalfway() {
        server.speed = 1_500_000
        val t = transfer(connections = 4)
        val other = Random(9).nextBytes(data.size)
        thread {
            while (t.progress().downloaded < 5_000_000) Thread.sleep(5)
            server.body = other
            server.etag = "\"v2\""
            server.speed = 0
        }
        check(t.run(), other)
    }

    @Test fun worksWithoutRangeSupport() {
        server.ranges = false
        check(transfer().run())
        assertEquals("one size check, one download", 2, server.requests.get())
    }

    @Test fun worksWithoutRangesOrLength() {
        server.ranges = false
        server.sendLength = false
        check(transfer().run())
    }

    @Test fun retriesPlainStreamAfterDrop() {
        server.ranges = false
        server.drops.set(3) // The size check uses the first of these.
        check(transfer().run())
    }

    @Test fun returnsToTheOriginalAddressWhenTheRedirectExpires() {
        server.redirect = "/start" to "/signed-1"
        server.speed = 3_000_000
        val t = transfer("/start", connections = 4)
        thread {
            while (t.progress().downloaded < 5_000_000) Thread.sleep(5)
            server.redirect = "/start" to "/signed-2"
            server.expired = "/signed-1"
        }
        val files = t.run()
        check(files)
        assertEquals("signed-1", files[0].name)
    }

    @Test fun reportsMissingFileAtOnce() {
        val started = System.nanoTime()
        try {
            transfer("/missing").run()
            fail("expected an error")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.code)
        }
        assertTrue(System.nanoTime() - started < 1_000_000_000)
    }

    @Test fun givesUpWhenTheServerStaysDown() {
        val t = transfer()
        server.close()
        try {
            t.run()
            fail("expected an error")
        } catch (e: IOException) {
            // Expected.
        }
    }

    @Test fun keepsToTheSpeedLimit() {
        server.body = data.copyOf(4_000_000)
        val started = System.nanoTime()
        check(transfer(limit = 2_000_000).run(), data.copyOf(4_000_000))
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("took $seconds s", seconds in 1.7..3.0)
    }

    @Test fun handlesTinyAndEmptyFiles() {
        for (size in listOf(1, 0)) {
            server.body = ByteArray(size) { 5 }
            val files = transfer().run()
            check(files, server.body)
            files[0].delete()
        }
    }

    @Test fun namesTheFileFromTheServer() {
        server.body = ByteArray(10)
        server.disposition = "attachment; filename=\"x.bin\"; filename*=UTF-8''%E0%A6%97%E0%A6%BE%E0%A6%A8.mp3"
        assertEquals("গান.mp3", transfer().run()[0].name)
    }
}
