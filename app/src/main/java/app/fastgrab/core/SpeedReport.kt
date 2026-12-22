package app.fastgrab.core

import android.content.Context
import android.os.Build
import app.fastgrab.BuildConfig
import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Http
import app.fastgrab.engine.SpeedProbe
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shows where the time goes on this phone, as text that can be copied. Nothing is sent anywhere. */
object SpeedReport {
    private const val MB = 1024.0 * 1024.0

    fun text(engine: MediaEngine, test: String): String = buildString {
        appendLine("FastGrab ${BuildConfig.VERSION_NAME}, yt-dlp ${engine.version()}")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.SUPPORTED_ABIS.first()}, ${Runtime.getRuntime().availableProcessors()} cores")
        val links = engine.traces.latest()
        if (links.isEmpty()) appendLine("\nNo links yet. Open a video link, then come back.")
        for (trace in links) {
            appendLine()
            appendLine("${SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(trace.time))}  ${trace.link.substringAfter("://").take(60)}")
            appendLine(trace.text())
        }
        if (test.isNotEmpty()) {
            appendLine()
            appendLine("Speed test")
            append(test)
        }
    }.trimEnd()

    /**
     * Downloads the same video in different ways, a few seconds each, and throws the data away.
     * Blocks. [progress] gets the results so far.
     */
    fun test(context: Context, engine: MediaEngine, progress: (String) -> Unit) {
        val info = engine.latest ?: throw IOException("Open a video link first. The test uses the latest one.")
        val stream = (Formats.plan(info.formats, Choice.Type.VIDEO, 1080) ?: Formats.plan(info.formats, Choice.Type.M4A, 0))
            ?.streams?.first() ?: throw IOException("The latest link has no file to test with.")
        val link = stream.link!!
        val remote = Http.probe(link.url, link.headers)
        if (!remote.supportsRanges) throw IOException("This site only allows one connection.")
        val lines = StringBuilder("  ${stream.resolution}p file of %.0f MB\n".format(Locale.ROOT, remote.total / MB))
        progress(lines.toString())
        fun measure(name: String, connections: Int, request: Long, file: File? = null) {
            val speed = SpeedProbe(link.copy(url = remote.url), remote.total, connections, request, file).run()
            lines.append("  %-34s %5.1f MB/s\n".format(Locale.ROOT, name, speed / MB))
            progress(lines.toString())
        }
        val short = 8L * 1024 * 1024
        for (connections in listOf(4, 8, 16, 32)) measure("$connections connections", connections, short)
        measure("16 connections, long requests", 16, 64L * 1024 * 1024)
        Storage.workDir(0).mkdirs()
        measure("16 connections, saved to storage", 16, short, File(Storage.workDir(0), "speed-test"))
        Storage.workDir(0).deleteRecursively()
    }
}
