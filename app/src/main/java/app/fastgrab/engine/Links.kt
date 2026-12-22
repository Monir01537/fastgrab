package app.fastgrab.engine

enum class LinkKind {
    /** Magnet link or .torrent file. */
    TORRENT,

    /** A site we know holds videos, so yt-dlp gets it straight away. */
    MEDIA,

    /** Could be a file or a page. Ask the server. */
    UNKNOWN,
}

object Links {
    private val inText = Regex("(?i)(magnet:\\?\\S+|https?://\\S+)")
    private val bareAddress = Regex("(?i)^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}(?:[/?#]\\S*)?$")
    private val mediaHosts = listOf(
        "youtube.com", "youtu.be", "facebook.com", "fb.watch", "instagram.com", "tiktok.com",
        "twitter.com", "x.com", "vimeo.com", "dailymotion.com", "soundcloud.com", "reddit.com",
        "twitch.tv", "bilibili.com", "pinterest.com", "threads.net", "threads.com",
    )

    /** Apps often share "Look at this! https://…", so pick the link out of the text. */
    fun find(text: String): String? {
        val trimmed = text.trim()
        val match = inText.find(trimmed)?.value
        if (match != null) return match.trimEnd('.', ',', ';', '!', ')', ']', '>', '"', '\'', '”', '’')
        return if (bareAddress.matches(trimmed)) "https://$trimmed" else null
    }

    fun kindOf(link: String): LinkKind {
        if (link.startsWith("magnet:", ignoreCase = true)) return LinkKind.TORRENT
        val address = link.substringAfter("://")
        val path = address.substringBefore('#').substringBefore('?')
        if (path.endsWith(".torrent", ignoreCase = true)) return LinkKind.TORRENT
        val host = path.substringBefore('/').substringAfterLast('@').substringBefore(':').lowercase()
        val isMedia = mediaHosts.any { host == it || host.endsWith(".$it") }
        return if (isMedia) LinkKind.MEDIA else LinkKind.UNKNOWN
    }

    /** Web pages and stream playlists need yt-dlp. Anything else is a plain file. */
    fun isPage(mime: String?): Boolean = when (mime) {
        null -> false
        "text/html", "application/xhtml+xml" -> true
        "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl",
        "application/dash+xml" -> true
        else -> false
    }

    /** The name carried inside a magnet link. */
    fun magnetName(link: String): String? =
        Regex("[?&]dn=([^&]+)").find(link)?.groupValues?.get(1)?.let {
            runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull()
        }?.takeIf { it.isNotBlank() }
}
