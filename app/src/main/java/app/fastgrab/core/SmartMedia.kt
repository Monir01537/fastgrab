package app.fastgrab.core

import android.util.Log
import app.fastgrab.engine.Choice
import app.fastgrab.engine.ContentChangedException
import app.fastgrab.engine.DirectMedia
import app.fastgrab.engine.FileNames
import app.fastgrab.engine.Formats
import app.fastgrab.engine.HttpStatusException
import app.fastgrab.engine.LinkKind
import app.fastgrab.engine.Links
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.Mp3Maker
import app.fastgrab.engine.Mp4Join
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
    @Volatile private var maker: Mp3Maker? = null
    @Volatile private var preview: File? = null
    @Volatile private var step = -1f
    @Volatile private var stepStarted = 0L

    override fun progress(): Progress {
        val now = current?.progress() ?: return Progress(item.downloaded, item.total, stage = Stage.CONNECTING, title = title)
        val step = maker?.progress ?: step
        val spent = (System.nanoTime() - stepStarted) / 1e9
        return Progress(
            now.downloaded, if (now.total > 0) now.total else item.total, now.speed, now.cells, now.stage, title ?: now.title,
            step = step, preview = preview,
            // The first moments say little about the rest.
            stepSecondsLeft = if (step > 0.02f && spent > 2) (spent * (1 - step) / step).toLong() else -1,
        )
    }

    override fun cancel() {
        cancelled = true
        current?.cancel()
        maker?.cancel()
        converter?.destroy()
    }

    override fun run(): List<File> {
        if (item.headers.isNotEmpty()) engine.rememberHeaders(item.source, item.headers)
        val info = try {
            named(engine.lookup(item.source))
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

    /** A video that was found on a page keeps the title of that page. */
    private fun named(info: MediaInfo): MediaInfo =
        if (item.headers.isEmpty() || Links.kindOf(item.source) == LinkKind.MEDIA) info else info.copy(title = item.title)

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
        finish = { inputs, folder -> finish(plan, info, inputs, folder, trace) },
    )

    // ---- The last step ------------------------------------------------------------------

    /** Makes one file out of what was downloaded, with as little work as possible. */
    private fun finish(plan: Plan, info: MediaInfo, inputs: List<File>, folder: File, trace: Trace): File {
        val started = System.nanoTime()
        val steps = Formats.finish(plan, type)
        val label = plan.streams[0].resolution.let { if (type == Choice.Type.VIDEO && it > 0) " (${it}p)" else "" }
        val output = File(folder, FileNames.sanitize(info.title) + label + "." + steps.extension)
        val how = when {
            steps.arguments.isEmpty() -> "nothing to join".also { rename(inputs[0], output) }
            type == Choice.Type.MP3 -> mp3(plan, info, inputs[0], steps, folder, output)
            // Without copying anything. This takes a moment, however long the video is.
            canJoin(plan) && join(inputs, info) != null -> "joined in place".also { rename(inputs[0], output) }
            else -> "copied by FFmpeg".also { ffmpeg(inputs, steps, info, output) }
        }
        trace.mark("%s: %.1f s".format(Locale.ROOT, how, (System.nanoTime() - started) / 1e9))
        return output
    }

    private fun canJoin(plan: Plan) = type == Choice.Type.VIDEO || plan.streams[0].isAac

    /** Null when these files are of another kind. They are not changed then. */
    private fun join(inputs: List<File>, info: MediaInfo): Joined? = try {
        // An MP3 has no times of its own, so gaps would get lost there anyway.
        Joined(Mp4Join.join(inputs[0], inputs.getOrNull(1), info.title, evenly = type == Choice.Type.MP3) { cancelled })
    } catch (e: Mp4Join.Unsupported) {
        Log.i(MediaEngine.TAG, "cannot join in place: ${e.message}")
        null
    }

    private class Joined(val sound: Mp4Join.Sound?)

    private fun rename(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Could not save the finished file")
    }

    private fun mp3(
        plan: Plan, info: MediaInfo, input: File, steps: Formats.Finish, folder: File, output: File,
    ): String {
        val single = plan.streams[0].let { it.hasAudio && !it.hasVideo && it.audioCodec != "mp3" }
        // The downloaded sound becomes a normal file first. It can be played while the MP3 is being made.
        val sound = if (single) join(listOf(input), info)?.sound else null
        if (sound != null) preview = input
        if (sound != null && Mp3Maker.canSplit(sound)) {
            val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val work = Mp3Maker(input, File(folder, "parts"), output, info.title, sound, cores, engine::ffmpeg)
            stepStarted = System.nanoTime()
            maker = work
            try {
                if (cancelled) throw TransferCancelled()
                work.run()
                return "MP3 made on $cores cores"
            } catch (e: IOException) {
                if (cancelled) throw TransferCancelled()
                Log.w(MediaEngine.TAG, "the MP3 parts failed, making it in one piece", e)
            } finally {
                maker = null
                File(folder, "parts").deleteRecursively()
            }
        }
        ffmpeg(listOf(input), steps, info, output)
        return "MP3 made by FFmpeg"
    }

    private fun ffmpeg(inputs: List<File>, steps: Formats.Finish, info: MediaInfo, output: File) {
        stepStarted = System.nanoTime()
        val seconds = info.durationSeconds
        engine.convert(
            inputs, steps.arguments, info.title, output,
            progress = { if (seconds > 0) step = (it / seconds).toFloat().coerceIn(0f, 1f) },
        ) {
            converter = it
            if (cancelled) it.destroy()
        }
    }
}
