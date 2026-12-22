package app.fastgrab.core

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/** Everything lands in Download/FastGrab, where any file manager or player can find it. */
object Storage {
    val folder: File
        get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FastGrab")

    /** Unfinished files sit next to the finished ones, so finishing is an instant rename. */
    fun workDir(id: Long): File = File(folder, ".unfinished/$id")

    /** The permission to ask for, or null when nothing is missing. */
    fun missingPermission(context: Context): String? {
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) return null
        val granted = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        return if (granted) null else permission
    }

    /**
     * Moves finished files out of the work folder without ever replacing an existing file.
     * One at a time, or two downloads finishing together could both pick the same free name.
     */
    @Synchronized
    fun publish(context: Context, id: Long, files: List<File>): File {
        if (files.isEmpty()) throw IOException("The download produced no file")
        val moved = files.map { source ->
            val target = freeName(folder, source.name)
            if (!source.renameTo(target)) throw IOException("Could not move the finished file")
            target
        }
        workDir(id).deleteRecursively()
        val paths = moved.flatMap { it.walkTopDown().filter(File::isFile).take(500) }.map { it.path }
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        return moved.first()
    }

    fun delete(context: Context, path: String) {
        val file = File(path)
        // Only ever delete inside our own folder.
        if (!file.canonicalPath.startsWith(folder.canonicalPath + File.separator)) return
        file.deleteRecursively()
        MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
    }

    private fun freeName(folder: File, name: String): File {
        val first = File(folder, name)
        if (!first.exists()) return first
        val base = name.substringBeforeLast('.', name)
        val extension = name.substring(base.length)
        return generateSequence(1) { it + 1 }.map { File(folder, "$base ($it)$extension") }.first { !it.exists() }
    }

    /** Returns false when the file is gone or no app can handle it. */
    fun open(context: Context, path: String): Boolean = send(context, path, Intent.ACTION_VIEW)

    fun share(context: Context, path: String): Boolean = send(context, path, Intent.ACTION_SEND)

    private fun send(context: Context, path: String, action: String): Boolean {
        val file = File(path)
        if (!file.isFile) return false
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (action == Intent.ACTION_VIEW) {
            intent.setDataAndType(uri, mime)
        } else {
            intent.setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        }
        return try {
            val screen = if (action == Intent.ACTION_SEND) Intent.createChooser(intent, null) else intent
            context.startActivity(screen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }
}
