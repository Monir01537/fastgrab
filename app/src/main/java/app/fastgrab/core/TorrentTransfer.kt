package app.fastgrab.core

import android.content.Context
import android.os.Process as AndroidProcess
import app.fastgrab.engine.Aria2Output
import app.fastgrab.engine.Progress
import app.fastgrab.engine.Transfer
import app.fastgrab.engine.TransferCancelled
import java.io.File
import java.io.IOException

/** Downloads a magnet link or .torrent file with aria2, which runs as its own small program. */
class TorrentTransfer(
    private val context: Context,
    private val engine: MediaEngine,
    private val source: String,
    private val workDir: File,
    private val limitKb: Int,
) : Transfer {
    private val output = Aria2Output()

    @Volatile private var cancelled = false
    @Volatile private var process: Process? = null

    override fun progress(): Progress = output.progress

    override fun run(): List<File> {
        engine.prepare()
        if (!workDir.isDirectory && !workDir.mkdirs()) throw IOException("Could not create the download folder")
        val started = ProcessBuilder(command())
            .redirectErrorStream(true)
            .apply { environment()["LD_LIBRARY_PATH"] = libraries() }
            .start()
        process = started
        if (cancelled) started.destroy()
        try {
            started.inputStream.bufferedReader().use { reader ->
                // aria2 ends its status lines with either \r or \n. readLine accepts both.
                while (true) output.accept(reader.readLine() ?: break)
            }
        } catch (e: IOException) {
            if (!cancelled) throw e
        }
        val code = started.waitFor()
        process = null
        if (cancelled) throw TransferCancelled()
        if (code != 0) throw IOException(output.lastError ?: explain(code))
        return workDir.listFiles()
            ?.filterNot { it.extension == "aria2" || it.extension == "torrent" }
            .orEmpty()
    }

    override fun cancel() {
        cancelled = true
        // A normal stop, so aria2 can write down where it was.
        process?.destroy()
    }

    private fun command(): List<String> = listOf(
        File(context.applicationInfo.nativeLibraryDir, "libaria2c.so").path,
        "--no-conf=true",
        "--dir=${workDir.path}",
        "--continue=true",
        "--allow-overwrite=true",
        "--auto-save-interval=10",
        "--file-allocation=none",
        "--follow-torrent=mem",
        "--seed-time=0", // Stop when complete, which saves battery and data.
        "--bt-max-peers=60",
        "--max-overall-upload-limit=256K",
        "--max-overall-download-limit=${limitKb}K",
        "--enable-dht=true",
        "--dht-file-path=${File(context.filesDir, "dht.dat").path}",
        "--dht-entry-point=router.bittorrent.com:6881",
        "--ca-certificate=${File(packages(), "python/usr/etc/tls/cert.pem").path}",
        "--async-dns=false", // Android has no resolv.conf, so use the system's own lookup.
        "--summary-interval=1",
        "--console-log-level=warn",
        "--enable-color=false",
        "--stop-with-process=${AndroidProcess.myPid()}", // Never outlive the app.
        source,
    )

    private fun packages() = File(context.noBackupFilesDir, "youtubedl-android/packages")

    private fun libraries() =
        listOf("aria2c", "python").joinToString(":") { File(packages(), "$it/usr/lib").path }

    private fun explain(code: Int): String = when (code) {
        2, 6, 19 -> "Could not reach the network"
        9 -> "Not enough free storage"
        else -> "The torrent stopped (code $code)"
    }
}
