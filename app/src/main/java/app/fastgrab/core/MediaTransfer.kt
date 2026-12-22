package app.fastgrab.core

import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Progress
import app.fastgrab.engine.Transfer
import app.fastgrab.engine.TransferCancelled
import app.fastgrab.engine.YtDlpOutput
import java.io.File
import java.io.IOException

/** Lets yt-dlp do the whole download. Used when a video only comes in small fragments. */
class MediaTransfer(
    private val engine: MediaEngine,
    private val item: DownloadItem,
    private val workDir: File,
    private val prefs: Prefs,
) : Transfer {
    private val processId = "item-${item.id}-${System.nanoTime()}"
    private val output = YtDlpOutput(item.total)

    @Volatile private var cancelled = false
    @Volatile private var finished = false

    override fun progress(): Progress = output.progress

    override fun run(): List<File> {
        try {
            if (cancelled) throw TransferCancelled()
            if (!workDir.isDirectory && !workDir.mkdirs()) throw IOException("Could not create the download folder")
            engine.run(request(), processId, output::accept)
        } catch (e: IOException) {
            if (cancelled) throw TransferCancelled()
            throw e
        } finally {
            finished = true
        }
        if (cancelled) throw TransferCancelled()
        val file = output.filePath?.let(::File)?.takeIf { it.isFile } ?: largestFile()
        return listOf(file ?: throw IOException("The download produced no file"))
    }

    override fun cancel() {
        cancelled = true
        // The program may still be starting, so keep asking until it is gone.
        Thread({
            repeat(100) {
                if (finished) return@Thread
                runCatching { engine.stop(processId) }
                Thread.sleep(100)
            }
        }, "fg-stop").start()
    }

    private fun request() = engine.request(item.source).apply {
        val label = if (item.choice == Choice.Type.VIDEO && item.resolution > 0) " (${item.resolution}p)" else ""
        addOption("--paths", workDir.path)
        addOption("--output", "%(title).100B$label.%(ext)s")
        addOption("--windows-filenames")
        addOption("--no-mtime")
        addOption("--no-simulate")
        addOption("--no-quiet")
        addOption("--progress")
        addOption("--newline")
        addOption("--progress-template", YtDlpOutput.PROGRESS_TEMPLATE)
        addOption("--print", YtDlpOutput.PATH_TEMPLATE)
        addOption("--concurrent-fragments", prefs.connections)
        addOption("--retries", 10)
        addOption("--fragment-retries", 10)
        if (prefs.limitKb > 0) addOption("--limit-rate", "${prefs.limitKb}K")
        for ((flag, value) in Formats.options(item.choice ?: Choice.Type.VIDEO, item.resolution)) {
            if (value == null) addOption(flag) else addOption(flag, value)
        }
    }

    private fun largestFile(): File? = workDir.listFiles()
        ?.filter { it.isFile && it.extension !in setOf("part", "ytdl", "temp") }
        ?.maxByOrNull { it.length() }
}
