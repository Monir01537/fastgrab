package app.fastgrab.engine

/**
 * Finds the right number of connections by trying: as long as more connections bring more speed,
 * it adds some. Too many would only cost battery.
 */
class Tuner(private val start: Int, private val max: Int) {
    private var best = 0.0
    private var misses = 0
    private var settled = false

    /** How many connections to add, given the speed since the last call. Call this about once a second. */
    fun grow(current: Int, bytesPerSecond: Double): Int {
        if (settled || current >= max) return 0
        if (bytesPerSecond > best * 1.08) {
            best = bytesPerSecond
            misses = 0
            return minOf(maxOf(start / 2, 1), max - current)
        }
        // One slow second proves nothing. Three in a row mean that this is all there is.
        if (++misses >= 3) settled = true
        return 0
    }

    /** The server asked for fewer connections. */
    fun stop() {
        settled = true
    }
}
