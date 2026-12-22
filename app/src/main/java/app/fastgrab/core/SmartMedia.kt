package app.fastgrab.core

import android.util.Log
import app.fastgrab.engine.Choice
import app.fastgrab.engine.ContentChangedException
import app.fastgrab.engine.DirectMedia
import app.fastgrab.engine.FileNames
import app.fastgrab.engine.Formats
import app.fastgrab.engine.HttpStatusException
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.Plan
import app.fastgrab.engine.Progress
import app.fastgrab.engine.RateLimiter
import app.fastgrab.engine.Stage
import app.fastgrab.engine.Trace
import app.fastgrab.engine.Transfer
import app.fastgrab.engine.TransferCancelled
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Downloads from a video site the fastest way there is: straight from the site's servers over
 * many connections. When that is not possible, yt-dlp does the whole job instead.
 */
class SmartMedia(
    private val engine: MediaEngine,
    private val item: DownloadItem,
    private val workDir: File,
    private val prefs: Prefs,
) : Transfer {
    private val type = item.choice ?: Choice.Type.VIDEO

    @Volatile private var cancelled = false
    @Volatile private var current: Transfer? = null
    @Volatile private var converter: Process? = null
    @Volatile private var title: String? = null

    override fun progress(): Progress {
        val now = current?.progress() ?: return Progress(item.downloaded, item.total, stage = Stage.CONNECTING, title = title)
        return Progress(
            now.downloaded, if (now.total > 0) now.total else item.total, now.speed, now.cells, now.stage, title ?: now.title,
        )
    }

    override fun cancel() {
        cancelled = true
        current?.cancel()
        converter?.destroy()
    }

    override fun run(): List<File> {
        val info = try {
            engine.lookup(item.source)
        } catch (e: IOException) {
            if (cancelled) throw TransferCancelled()
            throw e
        }
        title = info.title
        val trace = engine.traces.of(item.source)
        val plan = Formats.plan(info.formats, type, item.resolution)
        if (plan != null) {
            try {
                val transfer = direct(plan, info, trace)
                val started = System.nanoTime()
                return start(transfer).also {
                    val seconds = (System.nanoTime() - started) / 1e9
                    val total = transfer.progress().downloaded
                    trace.mark("finished: %.1f MB, %.1f MB/s on average, up to %d connections".format(
                        Locale.ROOT, total / 1048576.0, total / 1048576.0 / seconds, transfer.used))
                }
            } catch (e: IOException) {
                if (cancelled) throw TransferCancelled()
                // Other errors mean the connection is the problem, and yt-dlp would not do better.
                if (e !is HttpStatusException && e !is ContentChangedException) throw e
                Log.w(MediaEngine.TAG, "direct download refused, using yt-dlp instead", e)
                trace.mark("direct download refused: ${e.message}")
                workDir.deleteRecursively()
            }
        }
        return start(MediaTransfer(engine, item, workDir, prefs))
    }

    private fun start(transfer: Transfer): List<File> {
        current = transfer
        if (cancelled) throw TransferCancelled()
        return transfer.run()
    }

    private fun direct(plan: Plan, info: MediaInfo, trace: Trace) = DirectMedia(
        plan = plan,
        workDir = workDir,
        connections = prefs.connections,
        limiter = RateLimiter(prefs.limitKb * 1024L),
        renew = {
            trace.mark("address refused, asking another way")
            Formats.plan(engine.lookup(item.source, fresh = true, notBy = info.reader).formats, type, item.resolution)
        },
        known = engine::known,
        onFirstData = { trace.mark("first data") },
        finish = { inputs, folder ->
            val steps = Formats.finish(plan, type)
            val label = plan.streams[0].resolution.let { if (type == Choice.Type.VIDEO && it > 0) " (${it}p)" else "" }
            val output = File(folder, FileNames.sanitize(info.title) + label + "." + steps.extension)
            if (steps.arguments.isEmpty()) {
                if (!inputs[0].renameTo(output)) throw IOException("Could not save the finished file")
            } else {
                engine.convert(inputs, steps.arguments, info.title, output) {
                    converter = it
                    if (cancelled) it.destroy()
                }
            }
            output
        },
    )
}
