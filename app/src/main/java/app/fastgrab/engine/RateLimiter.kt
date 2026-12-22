package app.fastgrab.engine

/** One speed limit shared by every connection. Zero means no limit. */
class RateLimiter(@Volatile var bytesPerSecond: Long = 0) {
    private val lock = Any()
    private var nextFree = 0L

    /** Waits until [bytes] fit under the limit. Returns early when [cancelled] turns true. */
    fun acquire(bytes: Int, cancelled: () -> Boolean) {
        val rate = bytesPerSecond
        if (rate <= 0) return
        val until = synchronized(lock) {
            val now = System.nanoTime()
            nextFree = maxOf(nextFree, now) + bytes * 1_000_000_000L / rate
            nextFree
        }
        while (!cancelled()) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            Thread.sleep(minOf(left, 200))
        }
    }
}
