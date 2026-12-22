package app.fastgrab.engine

import java.net.URLEncoder
import org.json.JSONObject

/** Title and picture, fetched long before the full list of qualities is ready. */
data class Preview(val title: String? = null, val thumbnail: String? = null)

object Previews {
    private val youtubeId = Regex(
        "(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|live/|embed/))([A-Za-z0-9_-]{11})",
    )

    /** Known from the link alone, without asking anyone. */
    fun instant(link: String): Preview =
        youtubeId.find(link)?.let { Preview(thumbnail = "https://i.ytimg.com/vi/${it.groupValues[1]}/hqdefault.jpg") }
            ?: Preview()

    /** Asks the site's public preview service. Null when it has none or does not answer. */
    fun fetch(link: String): Preview? {
        val host = link.substringAfter("://").substringBefore('/').lowercase()
        val service = when {
            youtubeId.containsMatchIn(link) -> "https://www.youtube.com/oembed?format=json&url="
            host.endsWith("tiktok.com") -> "https://www.tiktok.com/oembed?url="
            host.endsWith("vimeo.com") -> "https://vimeo.com/api/oembed.json?url="
            host.endsWith("soundcloud.com") -> "https://soundcloud.com/oembed?format=json&url="
            else -> return null
        }
        return try {
            val connection = Http.open(service + URLEncoder.encode(link, "UTF-8"))
            val body = connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            val json = JSONObject(body)
            Preview(
                title = json.optString("title", "").takeIf { it.isNotBlank() },
                thumbnail = instant(link).thumbnail ?: json.optString("thumbnail_url", "").takeIf { it.startsWith("https") },
            )
        } catch (e: Exception) {
            null
        }
    }
}
