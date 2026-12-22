package app.fastgrab.engine

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RaceTest {
    private val log = java.util.Collections.synchronizedList(ArrayList<String>())

    private fun answer(text: String, afterMs: Long) = { Thread.sleep(afterMs); text }
    private fun failing(text: String, afterMs: Long): () -> String = { Thread.sleep(afterMs); throw IOException(text) }
    private fun race(vararg runners: Runner<String>) = Race.run(runners.toList()) { log += it }

    private fun <T> within(ms: Long, block: () -> T): T {
        val started = System.nanoTime()
        return block().also { assertTrue("took too long", System.nanoTime() - started < ms * 1_000_000) }
    }

    @Test fun aFastAnswerNeverWakesTheBackup() {
        assertEquals("quick", within(400) { race(Runner("a", run = answer("quick", 50)), Runner("b", 500, run = answer("slow", 0))) })
        assertFalse(log.any { it.startsWith("b") })
    }

    @Test fun aFailureStartsTheBackupAtOnce() {
        assertEquals("backup", within(700) { race(Runner("a", run = failing("no", 20)), Runner("b", 5000, run = answer("backup", 20))) })
    }

    @Test fun aSlowMethodIsOvertaken() {
        assertEquals("backup", within(1200) { race(Runner("a", run = answer("late", 4000)), Runner("b", 200, run = answer("backup", 50))) })
    }

    @Test fun anAnswerThatIsNotGoodWaitsForABetterOne() {
        assertEquals("good", race(Runner("a", isGood = { false }, run = answer("poor", 0)), Runner("b", 100, run = answer("good", 50))))
        assertEquals("poor", race(Runner("a", isGood = { false }, run = answer("poor", 0)), Runner("b", 100, run = failing("no", 50))))
    }

    @Test fun theMostThoroughMethodExplainsTheFailure() {
        try {
            race(Runner("a", run = failing("first", 200)), Runner("b", 0, run = failing("second", 20)))
            fail("expected an error")
        } catch (e: IOException) {
            assertEquals("second", e.message)
        }
    }

    @Test fun aFinalWordEndsTheRace() {
        try {
            within(400) { race(Runner("a", run = { throw Unavailable("private") }), Runner("b", 1000, run = answer("x", 0))) }
            fail("expected an error")
        } catch (e: Unavailable) {
            assertFalse(log.any { it.startsWith("b") })
        }
    }

    @Test fun moreConnectionsOnlyWhileTheyHelp() {
        // Every connection brings 200 KB/s, up to 5 MB/s in total.
        val tuner = Tuner(8, 32)
        var connections = 8
        repeat(20) { connections += tuner.grow(connections, minOf(connections * 200_000.0, 5_000_000.0)) }
        assertTrue("$connections", connections in 24..32)

        val flat = Tuner(8, 32)
        connections = 8
        repeat(20) { connections += flat.grow(connections, 2_000_000.0) }
        assertEquals("one try is enough to see that it does not help", 12, connections)
    }

    @Test fun remembersTheLatestLinks() {
        val traces = Traces(keep = 2)
        for (link in listOf("a", "b", "c")) traces.open(link).mark("opened")
        assertEquals(listOf("c", "b"), traces.latest().map { it.link })
        traces.of("b").mark("answered")
        assertTrue(traces.of("b").text().contains("answered"))
    }
}
