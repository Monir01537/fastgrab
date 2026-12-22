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
    private val bareAddress = Regex("(?i)^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}(?::\\d{1,5})?(?:[/?#]\\S*)?$")
    private val numericAddress = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d{1,5})?(?:[/?#]\\S*)?$")
    private val fileName = Regex("(?i)\\.(zip|rar|7z|apk|iso|exe|pdf|epub|docx?|xlsx?|pptx?|mp4|mkv|webm|mov|avi|mp3|m4a|wav|flac|ogg|tar|gz)$")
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
        val path = link.substringAfter("://").substringBefore('#').substringBefore('?')
        if (path.endsWith(".torrent", ignoreCase = true)) return LinkKind.TORRENT
        return if (mediaHost(link) != null) LinkKind.MEDIA else LinkKind.UNKNOWN
    }

    fun host(link: String): String = link.substringAfter("://").substringBefore('#').substringBefore('?')
        .substringBefore('/').substringAfterLast('@').substringBefore(':').lowercase()

    /** The host without the part that only stands for a phone or desktop version. */
    fun site(link: String): String = host(link).let { host ->
        listOf("www.", "m.", "web.").find { host.startsWith(it) && host.count { c -> c == '.' } > 1 }?.let(host::removePrefix) ?: host
    }

    private fun mediaHost(link: String): String? = host(link).let { host ->
        mediaHosts.find { host == it || host.endsWith(".$it") }
    }

    /** True when a page shows one video, rather than a feed or a front page. */
    fun isVideoPage(link: String): Boolean {
        val address = link.substringAfter("://").substringBefore('#')
        val path = "/" + address.substringBefore('?').substringAfter('/', "").trimEnd('/')
        val query = "?" + address.substringAfter('?', "")
        fun query(name: String) = Regex("[?&]$name=[^&]+").containsMatchIn(query)
        fun path(pattern: String) = Regex(pattern).containsMatchIn(path)
        return when (mediaHost(link)) {
            null -> path != "/" && !host(link).startsWith("www.google.")
            "youtube.com" -> (path == "/watch" && query("v")) || path("^/(shorts|live|embed|clip)/.")
            "youtu.be", "fb.watch" -> path != "/"
            "facebook.com" -> (path.startsWith("/watch") && query("v")) || path("/(reel|videos|share)/.") ||
                (path.endsWith(".php") && (query("v") || query("story_fbid")))
            "instagram.com" -> path("/(reel|reels|p|tv)/.")
            "tiktok.com" -> path("/video/\\d") || host(link).let { it.startsWith("vm.") || it.startsWith("vt.") } || path("^/t/.")
            "twitter.com", "x.com" -> path("/status/\\d")
            "vimeo.com" -> path("/\\d+")
            "dailymotion.com" -> path("^/video/.")
            "reddit.com" -> path("/(comments|s)/.")
            else -> path != "/"
        }
    }

    /** What the search bar should open: a link as it is, anything else as a video search. */
    fun searchAddress(text: String): String =
        find(text) ?: ("https://m.youtube.com/results?search_query=" + java.net.URLEncoder.encode(text.trim(), "UTF-8"))

    /** What the browser's address bar should open: a website, or a web search for anything else. */
    fun webAddress(text: String): String {
        val typed = text.trim()
        if (numericAddress.matches(typed)) return "http://$typed"
        return find(typed) ?: ("https://www.google.com/search?q=" + java.net.URLEncoder.encode(typed, "UTF-8"))
    }

    /**
     * True for a website someone wants to visit, such as "bbc.com/news". A full link to a page is
     * more likely a video that was pasted to download it.
     */
    fun isWebsite(text: String): Boolean {
        val link = find(text) ?: return false
        val path = link.substringAfter("://").substringBefore('#').substringBefore('?').substringAfter('/', "")
        return when (kindOf(link)) {
            LinkKind.TORRENT -> false
            LinkKind.MEDIA -> !isVideoPage(link)
            LinkKind.UNKNOWN -> !fileName.containsMatchIn(path) && (path.isEmpty() || "://" !in text)
        }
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
