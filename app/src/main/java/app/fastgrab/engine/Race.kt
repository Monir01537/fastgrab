package app.fastgrab.engine

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One way to look up a link. It joins the race after [startAfterMs], or sooner when nobody else is left. */
class Runner<T>(
    val name: String,
    val startAfterMs: Long = 0,
    /** Decides whether an answer ends the race, or is only kept in case nothing better comes. */
    val isGood: (T) -> Boolean = { true },
    val run: () -> T,
)

/** The site has given its final word, such as "this video is private". No other method would do better. */
class Unavailable(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Runs several methods against each other, so that one slow or broken method never holds up the rest. */
object Race {
    private class Finish<T>(val index: Int, val result: Result<T>)

    /** Blocks until the first good answer. [log] hears about every start and finish. */
    fun <T> run(runners: List<Runner<T>>, log: (String) -> Unit = {}): T {
        require(runners.isNotEmpty())
        val finishes = LinkedBlockingQueue<Finish<T>>()
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        var next = 0
        var running = 0
        var spare: Result<T>? = null
        var failedIndex = -1
        var failure: Throwable? = null
        while (true) {
            while (next < runners.size && (running == 0 || elapsed() >= runners[next].startAfterMs)) {
                val index = next++
                val runner = runners[index]
                running++
                log("${runner.name} started")
                Thread({ finishes += Finish(index, runCatching(runner.run)) }, "fg-race-$index").start()
            }
            val finish = if (next < runners.size) {
                finishes.poll((runners[next].startAfterMs - elapsed()).coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: continue
            } else {
                finishes.take()
            }
            running--
            val runner = runners[finish.index]
            val error = finish.result.exceptionOrNull()
            if (error == null) {
                val good = runner.isGood(finish.result.getOrThrow())
                log(if (good) "${runner.name} answered" else "${runner.name} answered, but better qualities may exist")
                if (good) return finish.result.getOrThrow()
                if (spare == null) spare = finish.result
            } else {
                log("${runner.name} failed: ${error.message?.lineSequence()?.first()?.take(120) ?: error.javaClass.simpleName}")
                if (error is Unavailable) throw error
                // The last method in the list is the most thorough one, so its reason counts.
                if (finish.index > failedIndex) {
                    failedIndex = finish.index
                    failure = error
                }
            }
            if (running == 0 && next == runners.size) return spare?.getOrThrow() ?: throw failure!!
        }
    }
}
