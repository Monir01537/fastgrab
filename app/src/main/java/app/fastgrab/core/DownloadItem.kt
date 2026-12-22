package app.fastgrab.core

import app.fastgrab.engine.Choice
import app.fastgrab.engine.Progress

enum class Kind { FILE, MEDIA, TORRENT }

enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED }

/** One row in the list. This is what gets saved in the database. */
data class DownloadItem(
    val id: Long,
    val kind: Kind,
    /** Web address, magnet link, or the path of a .torrent file. */
    val source: String,
    val title: String,
    val choice: Choice.Type? = null,
    val resolution: Int = 0,
    val state: State = State.QUEUED,
    val downloaded: Long = 0,
    /** -1 when unknown. */
    val total: Long = -1,
    /** Where the finished file is. */
    val path: String? = null,
    val error: String? = null,
)

/** Values that change every second. They stay in memory to spare the storage. */
class Live(val progress: Progress, val speed: Long) {
    val secondsLeft: Long
        get() = if (progress.total > 0 && speed > 0) (progress.total - progress.downloaded) / speed else -1
}
