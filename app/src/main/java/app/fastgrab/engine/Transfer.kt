package app.fastgrab.engine

import java.io.File

/** A cheap snapshot of a running download. */
class Progress(
    val downloaded: Long = 0,
    /** -1 when unknown. */
    val total: Long = -1,
    /** Bytes per second as reported by the engine, or -1 to let the app measure it. */
    val speed: Long = -1,
    /** Fill level of each part of the file. Null when the engine works in one stream. */
    val cells: FloatArray? = null,
    val stage: Stage = Stage.DOWNLOADING,
    /** A better name, once the engine learns it. */
    val title: String? = null,
    /** How far the last step is, from 0 to 1. Negative when there is none that takes a while. */
    val step: Float = -1f,
    /** How long the last step still takes, or -1. */
    val stepSecondsLeft: Long = -1,
    /** Can be played already, while the last step goes on. */
    val preview: File? = null,
)

enum class Stage { CONNECTING, DOWNLOADING, FINISHING }

/** Something that can be downloaded. All three engines look the same to the queue. */
interface Transfer {
    /**
     * Blocks until the download is complete and returns what was saved in the work folder.
     * Throws [TransferCancelled] after [cancel].
     */
    fun run(): List<File>

    /** Stops quickly and keeps partial data, so the next [run] continues from there. */
    fun cancel()

    fun progress(): Progress
}
