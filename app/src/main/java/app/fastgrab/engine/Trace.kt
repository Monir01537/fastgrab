package app.fastgrab.engine

/** Writes down when each step of one link happened, for the speed report. */
class Trace(val link: String, val time: Long = System.currentTimeMillis()) {
    private val started = System.nanoTime()
    private val lines = ArrayList<String>()

    @Synchronized
    fun mark(what: String) {
        if (lines.size < MAX_LINES) lines += "  %6.2f s  %s".format(java.util.Locale.ROOT, (System.nanoTime() - started) / 1e9, what)
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")

    private companion object {
        const val MAX_LINES = 40
    }
}

/** The latest few links. */
class Traces(private val keep: Int = 5) {
    private val all = LinkedHashMap<String, Trace>()

    /** Starts a new record, unless this link was noticed moments ago. */
    @Synchronized
    fun open(link: String): Trace {
        all[link]?.takeIf { System.currentTimeMillis() - it.time < 10_000 }?.let { return it }
        all.remove(link)
        return Trace(link).also {
            all[link] = it
            while (all.size > keep) all.remove(all.keys.first())
        }
    }

    /** The current record of a link. */
    @Synchronized
    fun of(link: String): Trace = all[link] ?: open(link)

    /** Newest first. */
    @Synchronized
    fun latest(): List<Trace> = all.values.reversed()
}
