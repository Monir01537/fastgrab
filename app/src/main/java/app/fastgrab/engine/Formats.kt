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
    val formats: List<Format> = emptyList(),
    /** Which method found this. */
    val reader: String = "",
)

data class Format(
    val resolution: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val extension: String? = null,
    val bitrate: Double = 0.0,
    val bytes: Long = -1,
    /** Higher for the original language, lower for dubbed or altered sound. */
    val preference: Int = 0,
    /** Set when the file can be fetched directly over http. */
    val link: Link? = null,
) {
    val isH264 get() = videoCodec?.startsWith("avc") == true || videoCodec == "h264"
    val isAac get() = audioCodec?.startsWith("mp4a") == true || audioCodec == "aac"
}

/** The files to fetch for a choice: a complete video, picture plus sound, or sound alone. */
data class Plan(val streams: List<Format>)

object Formats {

    /** Shown while the real list is still loading. The nearest real quality is used. */
    val usual: List<Choice> =
        listOf(1080, 720, 480, 360).map { Choice(Choice.Type.VIDEO, it) } +
            Choice(Choice.Type.M4A) + Choice(Choice.Type.MP3)

    /** Reads a yt-dlp info object. */
    fun parse(json: String): MediaInfo {
        val root = JSONObject(json)
        // Facebook and Instagram posts often arrive as a list with a single video in it.
        val entry = root.optJSONArray("entries")?.optJSONObject(0) ?: root
        val duration = number(entry, "duration")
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
            formats = formats,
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
            videoCodec = video,
            audioCodec = audio,
            extension = text(json, "ext"),
            bitrate = bitrate,
            bytes = bytes,
            preference = json.optInt("language_preference", 0) -
                (if (text(json, "format_id")?.endsWith("-drc") == true) 1 else 0),
            link = link(json),
        )
    }

    /** Null for playlists of small fragments, which yt-dlp has to download itself. */
    private fun link(json: JSONObject): Link? {
        val url = text(json, "url") ?: return null
        if (json.optBoolean("in_parts", false)) return null
        val protocol = text(json, "protocol") ?: url.substringBefore(':')
        if (protocol != "https" && protocol != "http") return null
        val headers = LinkedHashMap<String, String>()
        json.optJSONObject("http_headers")?.let { all ->
            for (name in all.keys()) {
                // These are set by the engine itself.
                if (name.lowercase() !in setOf("accept-encoding", "range", "host")) headers[name] = all.optString(name, "")
            }
        }
        return Link(url, headers)
    }

    private val bestSound = compareBy<Format> { it.preference }.thenBy { it.isAac }.thenBy { it.bitrate }

    // H.264 plays with hardware decoding on every phone, which saves battery.
    private val bestVideo = compareBy<Format> { it.isH264 }.thenBy { it.preference }.thenBy { it.bitrate }

    private fun sound(formats: List<Format>): Format? = formats.filter { it.hasAudio && !it.hasVideo }.maxWithOrNull(bestSound)

    fun choices(formats: List<Format>): List<Choice> {
        val audio = sound(formats)
        val videos = formats.filter { it.hasVideo }
        val result = videos.map { it.resolution }.filter { it >= 100 }.distinct().sortedDescending().map { res ->
            val best = videos.filter { it.resolution == res }.maxWith(bestVideo)
            val extra = if (best.hasAudio) 0 else audio?.bytes ?: 0
            Choice(Choice.Type.VIDEO, res, if (best.bytes > 0) best.bytes + maxOf(extra, 0) else -1)
        }.toMutableList()
        if (result.isEmpty() && (videos.isNotEmpty() || formats.isEmpty())) result += Choice(Choice.Type.VIDEO)
        if (formats.isEmpty() || formats.any { it.hasAudio }) {
            result += Choice(Choice.Type.M4A, bytes = audio?.takeIf { it.isAac }?.bytes ?: -1)
            result += Choice(Choice.Type.MP3)
        }
        return result
    }

    /**
     * The few choices most people want: a small video, a good one and both kinds of music.
     * [last] is what was picked the time before, so it is always there too.
     */
    fun shortList(choices: List<Choice>, last: Choice): List<Choice> {
        val videos = choices.filter { it.type == Choice.Type.VIDEO }
        if (videos.size <= 2) return choices
        val wanted = listOf(nearest(videos, Choice(Choice.Type.VIDEO, 1080)), nearest(videos, Choice(Choice.Type.VIDEO, 360))) +
            if (last.type == Choice.Type.VIDEO) listOf(nearest(videos, last)) else emptyList()
        return choices.filter { it.type != Choice.Type.VIDEO || it in wanted }
    }

    /** True when the picture and the sound can be fetched directly, in a decent quality. */
    fun isGood(info: MediaInfo): Boolean {
        val direct = info.formats.filter { it.link != null }
        if (direct.none { it.hasAudio }) return false
        return info.formats.none { it.hasVideo } || direct.any { it.hasVideo && it.resolution >= 360 }
    }

    /** The real choice closest to what was asked for: never larger if that can be avoided. */
    fun nearest(choices: List<Choice>, wanted: Choice): Choice {
        val same = choices.filter { it.type == wanted.type }
        if (same.isEmpty()) return choices.first()
        if (wanted.resolution <= 0) return same.first()
        return same.filter { it.resolution in 1..wanted.resolution }.maxByOrNull { it.resolution }
            ?: same.minBy { it.resolution }
    }

    /** Which files to fetch directly. Null when only yt-dlp can download this. */
    fun plan(formats: List<Format>, type: Choice.Type, resolution: Int): Plan? {
        val direct = formats.filter { it.link != null }
        if (type != Choice.Type.VIDEO) {
            val best = sound(direct)
                // Sites with only complete videos: take the smallest one and keep its sound.
                ?: direct.filter { it.hasAudio }.minWithOrNull(compareBy({ it.bytes <= 0 }, { it.bytes }, { it.resolution }))
            return best?.let { Plan(listOf(it)) }
        }
        val videos = formats.filter { it.hasVideo }
        val target = if (resolution <= 0) videos.maxOfOrNull { it.resolution } else {
            videos.map { it.resolution }.filter { it in 1..resolution }.maxOrNull()
                ?: videos.map { it.resolution }.filter { it > 0 }.minOrNull() ?: 0
        } ?: return null
        val video = videos.filter { it.resolution == target && it.link != null }.maxWithOrNull(bestVideo) ?: return null
        if (video.hasAudio) return Plan(listOf(video))
        val sound = sound(direct)
        // There is sound, but only in a form we cannot fetch directly.
        if (sound == null && formats.any { it.hasAudio }) return null
        return Plan(listOfNotNull(video, sound))
    }

    /** What FFmpeg has to do with the fetched files. Null when the file is ready as it is. */
    class Finish(val extension: String, val arguments: List<String>)

    fun finish(plan: Plan, type: Choice.Type): Finish {
        val first = plan.streams[0]
        return when (type) {
            Choice.Type.MP3 -> Finish(
                "mp3",
                listOf("-map", "0:a:0", "-vn") +
                    if (first.audioCodec == "mp3") listOf("-c:a", "copy") else listOf("-c:a", "libmp3lame", "-q:a", "2"),
            )
            Choice.Type.M4A -> Finish(
                "m4a",
                listOf("-map", "0:a:0", "-vn") +
                    if (first.isAac) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "160k"),
            )
            Choice.Type.VIDEO -> {
                val old = plan.streams.any { it.videoCodec?.startsWith("vp8") == true || it.audioCodec == "vorbis" }
                val extension = if (old) "mkv" else "mp4"
                val inputs = if (plan.streams.size == 2) listOf("-map", "0:v:0", "-map", "1:a:0") else emptyList()
                if (plan.streams.size == 1 && first.hasAudio) {
                    Finish(first.extension?.takeIf { it.length in 2..4 } ?: "mp4", emptyList())
                } else {
                    Finish(extension, inputs + listOf("-c", "copy"))
                }
            }
        }
    }

    /** yt-dlp options for a choice, as flag and value pairs. */
    fun options(type: Choice.Type, resolution: Int): List<Pair<String, String?>> = when (type) {
        Choice.Type.VIDEO -> listOf(
            "-f" to "bv*+ba/b",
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
