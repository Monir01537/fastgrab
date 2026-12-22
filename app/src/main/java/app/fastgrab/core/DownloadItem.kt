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
    /** Web address of a preview picture. */
    val thumbnail: String? = null,
    /** Length in seconds, or 0. */
    val duration: Long = 0,
    /** What the web page sent along, for servers that refuse everyone else. Forgotten once the file is there. */
    val headers: Map<String, String> = emptyMap(),
) {
    val content: Content get() = Content.of(path ?: title, choice)
}

enum class Content {
    VIDEO, MUSIC, OTHER;

    companion object {
        private val video = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "mpg", "mpeg")
        private val music = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac", "wma", "amr")

        fun of(name: String, choice: Choice.Type? = null): Content = when (name.substringAfterLast('.', "").lowercase()) {
            in video -> VIDEO
            in music -> MUSIC
            else -> when (choice) {
                null -> OTHER
                Choice.Type.VIDEO -> VIDEO
                else -> MUSIC
            }
        }
    }
}

/** Values that change every second. They stay in memory to spare the storage. */
class Live(val progress: Progress, val speed: Long) {
    val secondsLeft: Long
        get() = if (progress.total > 0 && speed > 0) (progress.total - progress.downloaded) / speed else -1
}
