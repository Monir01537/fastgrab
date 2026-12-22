package app.fastgrab.engine

/**
 * Turns yt-dlp output into one steady progress value.
 * Video and sound arrive as two separate downloads, so finished parts are added up.
 */
class YtDlpOutput(private val expectedTotal: Long) {
    private var finishedParts = 0L
    private var current = 0L
    private var currentTotal = -1L
    private var speed = -1L
    private var stage = Stage.CONNECTING

    @Volatile var filePath: String? = null
        private set

    @Volatile var progress = Progress(total = expectedTotal, stage = Stage.CONNECTING)
        private set

    fun accept(rawLine: String) {
        val line = rawLine.trim()
        when {
            line.startsWith(PROGRESS) -> {
                val fields = line.removePrefix(PROGRESS).split('|')
                val done = number(fields, 0) ?: return
                val total = number(fields, 1) ?: number(fields, 2) ?: -1L
                // A counter that starts over means the next part has begun.
                if (done < current / 2 && currentTotal > 0 && current >= currentTotal * 9 / 10) {
                    finishedParts += current
                }
                current = done
                currentTotal = total
                speed = number(fields, 3) ?: -1L
                stage = Stage.DOWNLOADING
            }
            line.startsWith(PATH) -> filePath = line.removePrefix(PATH)
            finishing.any(line::startsWith) -> {
                stage = Stage.FINISHING
                speed = 0
            }
            else -> return
        }
        val done = finishedParts + current
        val known = if (currentTotal > 0) finishedParts + currentTotal else -1L
        progress = Progress(done, maxOf(known, expectedTotal), speed, stage = stage)
    }

    private fun number(fields: List<String>, index: Int): Long? =
        fields.getOrNull(index)?.trim()?.toDoubleOrNull()?.toLong()

    companion object {
        private const val PROGRESS = "FGPROGRESS|"
        private const val PATH = "FGPATH|"
        private val finishing = listOf("[Merger]", "[ExtractAudio]", "[VideoConvertor]", "[VideoRemuxer]")

        const val PROGRESS_TEMPLATE = "download:" + PROGRESS +
            "%(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
            "%(progress.total_bytes_estimate)s|%(progress.speed)s"
        const val PATH_TEMPLATE = "after_move:$PATH%(filepath)s"

        /** True when a newer version of yt-dlp would give the same answer. */
        fun isFinal(message: String?): Boolean {
            val text = message.orEmpty()
            return listOf("Unsupported URL", "rivate video", "This video is private", "DRM", "Unable to download webpage", "timed out")
                .any { it in text }
        }

        /** True when the site would answer someone who is signed in. */
        fun needsAccount(message: String?): Boolean =
            listOf("login", "log in", "logged-in", "cookies", "sign in", "registered users").any { it in message.orEmpty().lowercase() }

        /** The useful part of a long yt-dlp error, in words a person can act on. */
        fun explain(message: String?): String {
            val text = message.orEmpty()
            val line = text.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("ERROR:") }
                ?.removePrefix("ERROR:")?.trim()?.replace(Regex("^\\[[^]]+]\\s*(?:\\S+:\\s*)?"), "")
            return when {
                Regex("\\bDRM\\b").containsMatchIn(text) -> "This video is protected and cannot be downloaded"
                text.contains("Unsupported URL") -> "No video found at this link"
                text.contains("Private video") || text.contains("This video is private") -> "This video is private"
                text.contains("Sign in to confirm") -> "The site wants a sign-in. Try again later or on another network"
                text.contains("login", ignoreCase = true) || text.contains("log in", ignoreCase = true) ||
                    text.contains("cookies") -> "This video needs an account, so it cannot be downloaded here"
                text.contains("Unable to download webpage") || text.contains("getaddrinfo") ||
                    text.contains("timed out") -> "Could not reach the site. Check your connection"
                !line.isNullOrBlank() -> line.take(160)
                else -> "That did not work. Update the video engine in Settings, then try again"
            }
        }
    }
}

/** Reads the status lines aria2 prints while it downloads a torrent. */
class Aria2Output {
    @Volatile var progress = Progress(stage = Stage.CONNECTING)
        private set

    @Volatile var lastError: String? = null
        private set

    private var title: String? = null

    fun accept(rawLine: String) {
        val line = rawLine.trim()
        if (line.startsWith("FILE:")) {
            val path = line.removePrefix("FILE:").trim()
            // While it only has the magnet link, aria2 reports "[METADATA]name".
            if (!path.startsWith("[")) {
                title = path.replace(Regex("\\s*\\(\\d+more\\)$"), "").substringAfterLast('/')
            }
            return
        }
        if ("errorCode=" in line || "[ERROR]" in line) {
            lastError = line.substringAfter("errorCode=").substringAfter(' ').take(160)
            return
        }
        val match = status.find(line) ?: return
        val done = bytes(match.groupValues[1])
        val total = bytes(match.groupValues[2])
        val speed = Regex("DL:([0-9.]+[KMGT]?i?B)").find(line)?.let { bytes(it.groupValues[1]) } ?: 0
        progress = Progress(
            downloaded = done,
            total = if (total > 0) total else -1,
            speed = speed,
            stage = if (total > 0 && title != null) Stage.DOWNLOADING else Stage.CONNECTING,
            title = title,
        )
    }

    companion object {
        private val status = Regex("\\[#[0-9a-f]+ (?:SEED\\([^)]*\\) )?([0-9.]+[KMGT]?i?B)/([0-9.]+[KMGT]?i?B)")

        /** "1.5GiB" gives 1610612736. */
        fun bytes(text: String): Long {
            val number = text.takeWhile { it.isDigit() || it == '.' }.toDoubleOrNull() ?: return 0
            val scale = when (text.dropWhile { it.isDigit() || it == '.' }.firstOrNull()) {
                'K' -> 1L shl 10
                'M' -> 1L shl 20
                'G' -> 1L shl 30
                'T' -> 1L shl 40
                else -> 1L
            }
            return (number * scale).toLong()
        }
    }
}
