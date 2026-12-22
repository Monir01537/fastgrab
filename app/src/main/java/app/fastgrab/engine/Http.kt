package app.fastgrab.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** The person paused or removed the download. Never shown as an error. */
class TransferCancelled : Exception("Cancelled")

class HttpStatusException(val code: Int, val retryAfterMs: Long = 0) :
    IOException("Server answered HTTP $code")

/** The file on the server is no longer the one we started downloading. */
class ContentChangedException : IOException("The file changed on the server")

/** An address together with the request headers it needs. */
data class Link(val url: String, val headers: Map<String, String> = emptyMap())

/** What a server told us about a URL before the download starts. */
data class RemoteFile(
    /** Address after redirects. */
    val url: String,
    val name: String,
    /** Size in bytes, or -1 when the server does not say. */
    val total: Long,
    val supportsRanges: Boolean,
    /** ETag or Last-Modified, used to make sure a resumed file is still the same file. */
    val validator: String?,
    val mime: String?,
)

object Http {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    private const val CONNECT_TIMEOUT = 15_000
    private const val READ_TIMEOUT = 20_000
    private const val MAX_REDIRECTS = 10

    /**
     * Opens [address] and follows redirects by hand, because HttpURLConnection
     * refuses to follow a redirect from http to https. The caller must close it.
     * [onOpen] sees every connection before it blocks, so a pause can cut it off.
     */
    fun open(
        address: String,
        range: String? = null,
        ifRange: String? = null,
        headers: Map<String, String> = emptyMap(),
        onOpen: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var url = URL(address)
        val firstHost = url.host
        repeat(MAX_REDIRECTS) {
            if (url.protocol != "http" && url.protocol != "https") {
                throw IOException("Unsupported address: ${url.protocol}")
            }
            val connection = url.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "*/*")
            for ((name, value) in headers) {
                // Cookies belong to the site that set them. Never pass them on to another host.
                if (name.equals("Cookie", ignoreCase = true) && url.host != firstHost) continue
                connection.setRequestProperty(name, value)
            }
            // Without this Android may gzip the reply, which breaks byte ranges.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) connection.setRequestProperty("Range", range)
            if (range != null && ifRange != null) connection.setRequestProperty("If-Range", ifRange)
            onOpen(connection)
            val code = try {
                connection.responseCode
            } catch (e: RuntimeException) {
                // Happens when another thread closes the connection at the wrong moment.
                throw IOException("The connection was closed", e)
            }
            when (code) {
                301, 302, 303, 307, 308 -> {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location.isNullOrBlank()) throw IOException("Redirect without an address")
                    url = URL(url, location)
                }
                else -> return connection
            }
        }
        throw IOException("Too many redirects")
    }

    /** Asks for one byte. That reveals size, name and resume support in a single request. */
    fun probe(
        address: String,
        headers: Map<String, String> = emptyMap(),
        onOpen: (HttpURLConnection) -> Unit = {},
    ): RemoteFile {
        val connection = open(address, range = "bytes=0-0", headers = headers, onOpen = onOpen)
        var reusable = false
        try {
            val code = connection.responseCode
            val mime = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
            var total = -1L
            var ranges = false
            when (code) {
                206 -> {
                    total = totalFromContentRange(connection.getHeaderField("Content-Range"))
                    ranges = total > 0
                    // Read the single byte to the end, so the download can reuse this connection.
                    reusable = connection.inputStream.use { it.read(); it.read() } < 0
                }
                200 -> total = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                416 -> total = totalFromContentRange(connection.getHeaderField("Content-Range"))
                    .coerceAtLeast(0)
                else -> throw statusError(connection, code)
            }
            val finalUrl = connection.url.toString()
            return RemoteFile(
                url = finalUrl,
                name = FileNames.fromResponse(
                    connection.getHeaderField("Content-Disposition"), finalUrl, mime,
                ),
                total = total,
                supportsRanges = ranges,
                validator = validatorOf(connection),
                mime = mime,
            )
        } finally {
            if (!reusable) connection.disconnect()
        }
    }

    /** The first bytes of a file. */
    fun start(address: String, headers: Map<String, String> = emptyMap(), size: Int): ByteArray {
        val connection = open(address, range = "bytes=0-${size - 1}", headers = headers)
        try {
            if (connection.responseCode != 206 && connection.responseCode != 200) throw statusError(connection, connection.responseCode)
            val bytes = ByteArray(size)
            var filled = 0
            connection.inputStream.use { input ->
                while (filled < size) {
                    val read = input.read(bytes, filled, size - filled)
                    if (read < 0) break
                    filled += read
                }
            }
            return bytes.copyOf(filled)
        } finally {
            connection.disconnect()
        }
    }

    /** A small text file, such as the list of a stream. */
    fun text(address: String, headers: Map<String, String> = emptyMap(), limit: Int = 4_000_000): String {
        val connection = open(address, headers = headers)
        try {
            if (connection.responseCode != 200) throw statusError(connection, connection.responseCode)
            val bytes = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    bytes.write(buffer, 0, read)
                    if (bytes.size() > limit) throw IOException("The list is too large")
                }
            }
            return bytes.toString("UTF-8")
        } finally {
            connection.disconnect()
        }
    }

    fun statusError(connection: HttpURLConnection, code: Int): HttpStatusException {
        val seconds = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0
        return HttpStatusException(code, seconds.coerceIn(0, 60) * 1000)
    }

    /** "bytes 0-0/1234" gives 1234. Returns -1 when the size is missing. */
    fun totalFromContentRange(header: String?): Long =
        header?.substringAfter('/', "")?.trim()?.toLongOrNull() ?: -1L

    /** "bytes 500-999/1234" gives 500. Returns -1 when it cannot be read. */
    fun startFromContentRange(header: String?): Long =
        header?.trim()?.substringAfter(' ', "")?.substringBefore('-')?.trim()?.toLongOrNull() ?: -1L

    private fun validatorOf(connection: HttpURLConnection): String? {
        val etag = connection.getHeaderField("ETag")?.trim()
        // Weak ETags are not allowed in If-Range.
        if (!etag.isNullOrEmpty() && !etag.startsWith("W/")) return etag
        return connection.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
    }
}

object FileNames {
    private const val MAX_BYTES = 150
    private val forbidden = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f\\u007f]")

    private val extensionByMime = mapOf(
        "video/mp4" to "mp4", "video/webm" to "webm", "video/x-matroska" to "mkv",
        "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/ogg" to "ogg",
        "image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/gif" to "gif",
        "application/pdf" to "pdf", "application/zip" to "zip",
        "application/x-7z-compressed" to "7z", "application/vnd.rar" to "rar",
        "application/vnd.android.package-archive" to "apk", "text/plain" to "txt",
    )

    fun fromResponse(disposition: String?, url: String, mime: String?): String {
        val raw = fromDisposition(disposition) ?: fromUrl(url) ?: "download"
        val clean = sanitize(raw)
        val hasExtension = clean.substringAfterLast('.', "").let { it.length in 1..8 }
        val extension = extensionByMime[mime]
        return if (!hasExtension && extension != null) "$clean.$extension" else clean
    }

    fun fromDisposition(header: String?): String? {
        if (header == null) return null
        // filename*=UTF-8''My%20File.zip wins over filename="My File.zip"
        Regex("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(header)?.let {
            val charset = it.groupValues[1].trim().ifEmpty { "UTF-8" }
            val value = it.groupValues[2].trim().trim('"')
            val decoded = decode(value, charset)
            if (!decoded.isNullOrBlank()) return decoded
        }
        val quoted = Regex("filename\\s*=\\s*\"((?:\\\\.|[^\"\\\\])*)\"", RegexOption.IGNORE_CASE)
            .find(header)?.groupValues?.get(1)?.replace(Regex("\\\\(.)"), "$1")
        val plain = quoted ?: Regex("filename\\s*=\\s*([^;\"]+)", RegexOption.IGNORE_CASE)
            .find(header)?.groupValues?.get(1)?.trim()
        return plain?.let(::repairUtf8)?.takeIf { it.isNotBlank() }
    }

    fun fromUrl(url: String): String? {
        val path = url.substringBefore('#').substringBefore('?').substringAfter("://")
        if ('/' !in path) return null
        return decode(path.substringAfterLast('/'), "UTF-8")?.takeIf { it.isNotBlank() }
    }

    /** Makes a name safe for phone storage and stops it from pointing at another folder. */
    fun sanitize(name: String): String {
        val clean = name.replace(forbidden, "_").trim().trimStart('.').trimEnd('.', ' ')
        if (clean.isBlank()) return "download"
        if (clean.toByteArray().size <= MAX_BYTES) return clean
        val dot = clean.lastIndexOf('.')
        val extension = if (dot > 0 && clean.length - dot <= 9) clean.substring(dot) else ""
        var base = clean.removeSuffix(extension)
        val room = MAX_BYTES - extension.toByteArray().size
        while (base.toByteArray().size > room) {
            // Drop whole characters, so an emoji is never cut in half.
            base = base.substring(0, base.offsetByCodePoints(base.length, -1))
        }
        return base.trimEnd() + extension
    }

    private fun decode(value: String, charset: String): String? = try {
        // URLDecoder turns '+' into a space, which is wrong in a file name.
        URLDecoder.decode(value.replace("+", "%2B"), charset)
    } catch (e: Exception) {
        value
    }

    /** Many servers send raw UTF-8 that arrives as Latin-1. Put it back together. */
    private fun repairUtf8(value: String): String {
        if (value.all { it.code < 128 } || value.any { it.code > 255 }) return value
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value.toByteArray(Charsets.ISO_8859_1))).toString()
        } catch (e: CharacterCodingException) {
            value
        }
    }
}
