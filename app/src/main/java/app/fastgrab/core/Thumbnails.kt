package app.fastgrab.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import app.fastgrab.engine.Http
import java.io.File
import java.util.concurrent.Semaphore

/** Small preview pictures. They are made once, kept on disk, and shown from memory. */
object Thumbnails {
    private const val WIDTH = 360
    private val memory = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** Decoding video frames is heavy, so only two at a time. */
    private val slots = Semaphore(2)

    fun cached(item: DownloadItem): Bitmap? = memory.get(item.id.toString())

    /** Blocks. Returns null when there is nothing to show. */
    fun load(context: Context, item: DownloadItem): Bitmap? {
        cached(item)?.let { return it }
        val file = file(context, item.id)
        if (file.isFile) return BitmapFactory.decodeFile(file.path)?.also { memory.put(item.id.toString(), it) }
        slots.acquire()
        val picture = try {
            fromFile(item) ?: item.thumbnail?.let(::fromWeb)
        } catch (e: Exception) {
            null
        } finally {
            slots.release()
        } ?: return null
        file.parentFile?.mkdirs()
        runCatching { file.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
        memory.put(item.id.toString(), picture)
        return picture
    }

    /** For previews of links that are not in the list yet. */
    fun fromWeb(address: String): Bitmap? {
        memory.get(address)?.let { return it }
        val connection = Http.open(address)
        try {
            if (connection.responseCode != 200 || connection.contentLength > 4_000_000) return null
            val bytes = connection.inputStream.use { it.readBytes() }
            return decode { options -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }
                ?.also { memory.put(address, it) }
        } catch (e: Exception) {
            return null
        } finally {
            connection.disconnect()
        }
    }

    private fun fromFile(item: DownloadItem): Bitmap? {
        val path = item.path?.takeIf { File(it).isFile } ?: return null
        return when (item.content) {
            Content.VIDEO -> read(path) { retriever ->
                // The very first frame is often black.
                val second = minOf(item.duration / 4, 3) * 1_000_000
                (retriever.getFrameAtTime(second) ?: retriever.frameAtTime)?.let(::shrink)
            }
            Content.MUSIC -> read(path) { retriever ->
                retriever.embeddedPicture?.let { bytes -> decode { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) } }
            }
            Content.OTHER ->
                if (path.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif")) {
                    decode { BitmapFactory.decodeFile(path, it) }
                } else {
                    null
                }
        }
    }

    /** Length in seconds, or 0 when the file is not a video or a song. */
    fun duration(file: File): Long =
        if (!file.isFile || Content.of(file.name) == Content.OTHER) 0
        else read(file.path) {
            it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000)
        } ?: 0

    fun forget(context: Context, id: Long) {
        memory.remove(id.toString())
        file(context, id).delete()
    }

    private fun file(context: Context, id: Long) = File(context.filesDir, "thumbnails/$id.jpg")

    private fun <T> read(path: String, block: (MediaMetadataRetriever) -> T?): T? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            block(retriever)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun decode(block: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        block(options)
        options.inSampleSize = Integer.highestOneBit((options.outWidth / WIDTH).coerceAtLeast(1))
        options.inJustDecodeBounds = false
        return block(options)
    }

    private fun shrink(picture: Bitmap): Bitmap =
        if (picture.width <= WIDTH) picture
        else Bitmap.createScaledBitmap(picture, WIDTH, (picture.height * WIDTH / picture.width).coerceAtLeast(1), true)
}
