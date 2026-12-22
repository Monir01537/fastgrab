package app.fastgrab.engine

import org.json.JSONObject

/** What the person picks in the quality list. */
data class Choice(
    val type: Type,
    /** Shorter side of the video in pixels, as in "720p". Zero means best available. */
    val resolution: Int = 0,
    /** Estimated size, or -1 when the site does not say. */
    val bytes: Long = -1,
) {
    enum class Type { VIDEO, M4A, MP3 }
}

data class MediaInfo(
    val title: String,
    val site: String,
    val durationSeconds: Long,
    val thumbnail: String?,
    val choices: List<Choice>,
)

data class Format(
    val resolution: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val isH264: Boolean,
    val isM4a: Boolean,
    val bitrate: Double,
    val bytes: Long,
)

object Formats {

    /** Reads the output of `yt-dlp --dump-single-json`. */
    fun parse(json: String): MediaInfo {
        val root = JSONObject(json)
        // Facebook and Instagram posts often arrive as a list with a single video in it.
        val entry = root.optJSONArray("entries")?.optJSONObject(0) ?: root
        val duration = entry.optDouble("duration", 0.0).let { if (it.isNaN()) 0.0 else it }
        val formats = ArrayList<Format>()
        val list = entry.optJSONArray("formats")
        if (list != null) {
            for (i in 0 until list.length()) {
                list.optJSONObject(i)?.let { read(it, duration) }?.let(formats::add)
            }
        }
        if (list != null && list.length() > 0 && formats.isEmpty()) {
            throw IllegalStateException("This video is protected and cannot be downloaded")
        }
        return MediaInfo(
            title = text(entry, "title") ?: text(root, "title") ?: "Video",
            site = text(entry, "extractor_key") ?: text(root, "extractor_key") ?: "",
            durationSeconds = duration.toLong(),
            thumbnail = text(entry, "thumbnail"),
            choices = choices(formats),
        )
    }

    private fun read(json: JSONObject, duration: Double): Format? {
        if (json.optBoolean("has_drm", false)) return null
        val video = text(json, "vcodec")
        val audio = text(json, "acodec")
        val width = json.optInt("width", 0)
        val height = json.optInt("height", 0)
        // Storyboards are preview pictures, not video.
        if (video == "none" && audio == "none") return null
        // Some sites leave the codecs out. A size in pixels still tells us it is a video.
        val hasVideo = if (video != null) video != "none" else (height > 0 || audio == null)
        val hasAudio = if (audio != null) audio != "none" else true
        val bitrate = number(json, "tbr")
        val bytes = listOf(number(json, "filesize"), number(json, "filesize_approx"), bitrate * 1000 / 8 * duration)
            .firstOrNull { it > 0 }?.toLong() ?: -1L
        return Format(
            resolution = if (width > 0 && height > 0) minOf(width, height) else maxOf(height, 0),
            hasVideo = hasVideo,
            hasAudio = hasAudio,
            isH264 = video?.startsWith("avc") == true || video == "h264",
            isM4a = !hasVideo && text(json, "ext") == "m4a",
            bitrate = bitrate,
            bytes = bytes,
        )
    }

    fun choices(formats: List<Format>): List<Choice> {
        val audio = formats.filter { it.hasAudio && !it.hasVideo }
            .maxWithOrNull(compareBy<Format> { it.isM4a }.thenBy { it.bitrate })
        val videos = formats.filter { it.hasVideo }
        val result = videos.map { it.resolution }.filter { it >= 100 }.distinct().sortedDescending().map { res ->
            // Mirrors the order yt-dlp uses below: H.264 first, then the better picture.
            val best = videos.filter { it.resolution == res }
                .maxWith(compareBy<Format> { it.isH264 }.thenBy { it.bitrate })
            val sound = if (best.hasAudio) 0 else audio?.bytes ?: 0
            Choice(Choice.Type.VIDEO, res, if (best.bytes > 0) best.bytes + maxOf(sound, 0) else -1)
        }.toMutableList()
        if (result.isEmpty() && (videos.isNotEmpty() || formats.isEmpty())) result += Choice(Choice.Type.VIDEO)
        if (formats.isEmpty() || formats.any { it.hasAudio }) {
            result += Choice(Choice.Type.M4A, bytes = audio?.takeIf { it.isM4a }?.bytes ?: -1)
            result += Choice(Choice.Type.MP3)
        }
        return result
    }

    /** yt-dlp options for a choice, as flag and value pairs. */
    fun options(type: Choice.Type, resolution: Int): List<Pair<String, String?>> = when (type) {
        Choice.Type.VIDEO -> listOf(
            "-f" to "bv*+ba/b",
            // H.264 with AAC plays with hardware decoding on every phone, which saves battery.
            "-S" to (if (resolution > 0) "res:$resolution," else "") + "vcodec:h264,acodec:aac",
            "--merge-output-format" to "mp4/mkv",
        )
        Choice.Type.M4A -> listOf("-f" to "ba[ext=m4a]/ba/b", "-x" to null, "--audio-format" to "m4a")
        Choice.Type.MP3 -> listOf(
            "-f" to "ba/b", "-x" to null, "--audio-format" to "mp3", "--audio-quality" to "2",
        )
    }

    private fun text(json: JSONObject, key: String): String? =
        if (json.isNull(key)) null else json.optString(key, "").takeIf { it.isNotBlank() }

    private fun number(json: JSONObject, key: String): Double =
        json.optDouble(key, 0.0).let { if (it.isNaN()) 0.0 else it }
}
