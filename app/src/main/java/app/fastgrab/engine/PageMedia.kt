package app.fastgrab.engine

import java.io.IOException
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** A video, song or stream that a web page has asked for. */
data class Candidate(
    val url: String,
    val kind: Kind,
    /** What the page sent along. Many servers refuse everyone else. */
    val headers: Map<String, String> = emptyMap(),
    /** True for the address that a player on the page names itself. */
    val playing: Boolean = false,
) {
    enum class Kind { FILE, HLS, DASH }
}

/** Everything the browser knows about a page at the moment Download is tapped. */
data class PageMedia(
    /** The page, or the file when a link leads straight to one. */
    val page: String,
    val title: String? = null,
    val image: String? = null,
    /** Length and height of the main player on the page, or 0. */
    val seconds: Double = 0.0,
    val height: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val candidates: List<Candidate> = emptyList(),
)

/** Listens to what a page loads and remembers what can be a video or music. */
class MediaSniffer {
    private class Seen(val candidate: Candidate, val time: Long)

    private val seen = LinkedHashMap<String, Seen>()

    /** Returns how many are known now. */
    @Synchronized
    fun see(url: String, headers: Map<String, String>): Int {
        val kind = kindOf(url, headers)
        if (kind != null && url !in seen) {
            seen[url] = Seen(Candidate(url, kind, keep(headers)), System.nanoTime())
            while (seen.size > MOST) seen.remove(seen.keys.first())
        }
        return seen.size
    }

    /** Another page begins. A player can be a little faster than the address, so [youngerThanMs] stays. */
    @Synchronized
    fun clear(youngerThanMs: Long = 0): Int {
        val limit = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(youngerThanMs)
        seen.values.removeAll { it.time < limit || youngerThanMs == 0L }
        return seen.size
    }

    @Synchronized
    fun all(): List<Candidate> = seen.values.map { it.candidate }

    companion object {
        private const val MOST = 60
        private val media = setOf("mp4", "webm", "m4v", "mov", "mkv", "flv", "3gp", "mp3", "m4a", "ogg", "opus", "wav", "flac")

        /** Small pieces of a stream, and things that are certainly something else. */
        private val other = setOf(
            "ts", "m4s", "cmfv", "cmfa", "aac", "vtt", "srt", "key", "js", "css", "json", "html", "htm", "php", "jpg", "jpeg",
            "png", "gif", "webp", "avif", "svg", "ico", "woff", "woff2", "ttf", "wasm", "xml",
        )
        private val useful = setOf("user-agent", "referer", "origin")

        fun keep(headers: Map<String, String>) = headers.filterKeys { it.lowercase() in useful }

        /** Null for everything that is not a video, music or the list of a stream. */
        fun kindOf(url: String, headers: Map<String, String> = emptyMap()): Candidate.Kind? {
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
            val path = url.substringAfter("://").substringBefore('#').substringBefore('?').lowercase()
            if ('/' !in path) return null
            val extension = path.substringAfterLast('/').substringAfterLast('.', "")
            if (extension == "m3u8" || extension == "m3u" || path.endsWith(".m3u8/")) return Candidate.Kind.HLS
            if (extension == "mpd") return Candidate.Kind.DASH
            if (extension in media) return Candidate.Kind.FILE
            if (extension in other) return null
            // Addresses without an ending: the browser asks in its own way when a player wants something.
            val byPlayer = headers.any { (name, value) ->
                when (name.lowercase()) {
                    "sec-fetch-dest" -> value == "video" || value == "audio"
                    "accept-encoding" -> value.startsWith("identity;q=1")
                    "range" -> value == "bytes=0-"
                    else -> false
                }
            }
            return if (byPlayer) Candidate.Kind.FILE else null
        }
    }
}

/** The list behind a stream: either its qualities, or its pieces. */
class HlsList(
    val variants: List<Variant>,
    /** Addresses of all lists this one refers to. */
    val children: Set<String>,
    val seconds: Double,
    /** Goes on for as long as the broadcast does. */
    val live: Boolean,
    /** Encrypted for certain devices only. */
    val locked: Boolean,
) {
    class Variant(val url: String, val bandwidth: Long, val height: Int, val hasVideo: Boolean)

    companion object {
        fun parse(text: String, address: String): HlsList? {
            if (!text.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("#EXTM3U")) return null
            val base = URL(address)
            fun full(link: String) = runCatching { URL(base, link).toString() }.getOrDefault(link)
            val variants = ArrayList<Variant>()
            val children = LinkedHashSet<String>()
            var seconds = 0.0
            var locked = false
            var pending: Map<String, String>? = null
            for (line in text.lineSequence().map { it.trim() }) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:") -> pending = attributes(line)
                    line.startsWith("#EXT-X-MEDIA:") -> attributes(line)["URI"]?.let { children += full(it) }
                    line.startsWith("#EXTINF:") -> seconds += line.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-SESSION-KEY:") -> {
                        val key = attributes(line)
                        val format = key["KEYFORMAT"] ?: "identity"
                        if (key["METHOD"].orEmpty().startsWith("SAMPLE-AES") || format != "identity") locked = true
                    }
                    line.isEmpty() || line.startsWith("#") -> Unit
                    else -> pending?.let { details ->
                        val size = details["RESOLUTION"]?.lowercase()?.split('x')?.mapNotNull { it.toIntOrNull() }.orEmpty()
                        val codecs = details["CODECS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        val url = full(line)
                        variants += Variant(
                            url, (details["AVERAGE-BANDWIDTH"] ?: details["BANDWIDTH"])?.toLongOrNull() ?: 0,
                            size.minOrNull() ?: 0,
                            hasVideo = size.size == 2 || codecs.isEmpty() || codecs.any { !it.startsWith("mp4a") && it != "opus" },
                        )
                        children += url
                        pending = null
                    }
                }
            }
            val ends = "#EXT-X-ENDLIST" in text || "#EXT-X-PLAYLIST-TYPE:VOD" in text
            return HlsList(variants, children, seconds, live = variants.isEmpty() && !ends, locked = locked)
        }

        /** NAME=value,NAME="quoted, value" */
        private fun attributes(line: String): Map<String, String> =
            Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(line.substringAfter(':'))
                .associate { it.groupValues[1] to it.groupValues[2].trim('"') }
    }
}

/** Finds out what the videos of a page really are, and which one the person means. */
object PageProbe {
    class Video(val candidate: Candidate, val info: MediaInfo, internal val score: Double, internal val children: Set<String> = emptySet())

    /** Thrown when a page only has videos that cannot be saved. The message says why. */
    class CannotSave(message: String) : IOException(message)

    /**
     * Asks about all candidates at once and returns the usable ones, the likeliest first.
     * [lookup] is for kinds that this app does not read itself.
     */
    fun videos(page: PageMedia, lookup: (Candidate) -> MediaInfo): List<Video> {
        val candidates = (page.candidates.filter { it.playing } + page.candidates.takeLast(MOST)).distinctBy { it.url }
        if (candidates.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(6, candidates.size))
        val problems = ArrayList<CannotSave>()
        try {
            val answers = candidates.map { pool.submit(Callable { runCatching { inspect(it, page, lookup) } }) }.map { it.get() }
            answers.forEach { answer -> (answer.exceptionOrNull() as? CannotSave)?.let(problems::add) }
            val found = together(answers.mapNotNull { it.getOrNull() })
            val children = found.flatMap { it.children }.map(::bare).toSet()
            // The list of a stream names lists for every quality. Only the first is worth showing.
            val main = found.filter { bare(it.candidate.url) !in children }.ifEmpty { found }
            if (main.isEmpty() && problems.isNotEmpty()) throw problems.first()
            return main.sortedByDescending { it.score }.distinctBy { bare(it.candidate.url) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Some players fetch picture and sound as two files. A video without sound gets the sound of the page. */
    private fun together(videos: List<Video>): List<Video> {
        fun Video.only() = info.formats.singleOrNull()?.takeIf { it.link != null }
        val silent = videos.filter { video -> video.only()?.let { it.hasVideo && !it.hasAudio } == true }
        val sounds = videos.filter { video -> video.only()?.let { it.hasAudio && !it.hasVideo } == true }
        val sound = sounds.maxByOrNull { it.info.formats[0].bytes } ?: return videos
        if (silent.isEmpty()) return videos
        return videos.filter { it !in sounds && it !in silent } + silent.map {
            val formats = it.info.formats + sound.info.formats
            Video(it.candidate, it.info.copy(formats = formats, choices = Formats.choices(formats)), it.score, it.children)
        }
    }

    /** Which tracks an MP4 has, from its start. Null when that does not tell. */
    fun tracks(start: ByteArray): Set<String>? {
        val text = String(start, Charsets.ISO_8859_1)
        val moov = text.indexOf("moov")
        if (text.length < 12 || text.substring(4, 8) != "ftyp" || moov < 4) return null
        val size = java.nio.ByteBuffer.wrap(start, moov - 4, 4).int
        if (size < 8 || moov - 4 + size > start.size) return null
        // Type, size, version and an unused number come before the kind of track.
        return Regex("hdlr").findAll(text.substring(moov, moov - 4 + size)).mapNotNull { match ->
            val at = moov + match.range.first + 12
            if (at + 4 <= text.length) text.substring(at, at + 4) else null
        }.filter { it == "vide" || it == "soun" }.toSet().ifEmpty { null }
    }

    private fun inspect(candidate: Candidate, page: PageMedia, lookup: (Candidate) -> MediaInfo): Video? = when (candidate.kind) {
        Candidate.Kind.HLS -> stream(candidate, page)
        Candidate.Kind.DASH -> lookup(candidate).let { video(candidate, it.copy(title = title(page)), page) }
        Candidate.Kind.FILE -> file(candidate, page)
    }

    private fun title(page: PageMedia) = page.title?.trim()?.takeIf { it.isNotEmpty() } ?: Links.host(page.page).removePrefix("www.").ifEmpty { "Video" }

    private fun video(candidate: Candidate, info: MediaInfo, page: PageMedia, bytes: Long = -1, children: Set<String> = emptySet()): Video {
        val matches = page.seconds > 0 && info.durationSeconds > 0 && abs(info.durationSeconds - page.seconds) < 3
        // Advertisements are short. The size stands in for the length when that is unknown.
        val size = if (info.durationSeconds > 0) info.durationSeconds * 150_000.0 else maxOf(bytes, 0).toDouble()
        val bonus = (if (candidate.playing) 1e13 else 0.0) + (if (matches) 1e12 else 0.0)
        return Video(candidate, info, bonus + size, children)
    }

    private fun stream(candidate: Candidate, page: PageMedia): Video? {
        val list = HlsList.parse(Http.text(candidate.url, candidate.headers), candidate.url) ?: return null
        // The list of qualities does not say how long the video is. The list of pieces does.
        val pieces = if (list.variants.isEmpty()) list else {
            val first = list.variants.first().url
            runCatching { HlsList.parse(Http.text(first, candidate.headers), first) }.getOrNull()
        }
        if (list.locked || pieces?.locked == true) throw CannotSave("This video is protected and cannot be downloaded")
        if (pieces?.live == true) throw CannotSave("This is a live broadcast. It can be saved once it has ended")
        val seconds = pieces?.seconds ?: page.seconds
        fun bytes(bandwidth: Long) = (bandwidth / 8.0 * seconds).toLong().takeIf { it > 0 } ?: -1
        val formats = list.variants.map {
            Format(it.height, it.hasVideo, hasAudio = true, bitrate = it.bandwidth / 1000.0, bytes = bytes(it.bandwidth))
        }.ifEmpty { listOf(Format(page.height, hasVideo = true, hasAudio = true)) }
        return video(candidate, info(page, formats, seconds.toLong()), page, children = list.children)
    }

    private fun file(candidate: Candidate, page: PageMedia): Video? {
        val remote = Http.probe(candidate.url, candidate.headers)
        val mime = remote.mime.orEmpty()
        if ("mpegurl" in mime) return stream(candidate.copy(kind = Candidate.Kind.HLS), page)
        val extension = remote.name.substringAfterLast('.', "").lowercase()
        val tracks = if ("mp4" in mime || extension in setOf("mp4", "m4v", "mov", "m4a")) {
            runCatching { tracks(Http.start(candidate.url, candidate.headers, 128 * 1024)) }.getOrNull()
        } else {
            null
        }
        val isMusic = tracks == setOf("soun") || mime.startsWith("audio/") || (!mime.startsWith("video/") && extension in setOf("mp3", "m4a", "ogg", "opus", "wav", "flac"))
        val isMedia = isMusic || mime.startsWith("video/") || MediaSniffer.kindOf("http://a/$extension.$extension") == Candidate.Kind.FILE
        if (!isMedia || remote.total in 0..MIN_BYTES) return null
        val format = Format(
            if (isMusic) 0 else page.height, hasVideo = !isMusic, hasAudio = tracks == null || "soun" in tracks, extension = extension.ifEmpty { "mp4" },
            audioCodec = if (extension == "mp3") "mp3" else null, bytes = remote.total, link = Link(candidate.url, candidate.headers),
        )
        val seconds = if (candidate.playing) page.seconds.toLong() else 0
        return video(candidate, info(page, listOf(format), seconds), page, remote.total)
    }

    private fun info(page: PageMedia, formats: List<Format>, seconds: Long) = MediaInfo(
        title(page), Links.host(page.page), seconds, page.image, Formats.choices(formats), formats, reader = "browser",
    )

    private fun bare(url: String) = url.substringBefore('#').substringBefore('?')

    private const val MOST = 12

    /** Smaller ones are buttons, sounds or pieces of something else. */
    private const val MIN_BYTES = 60_000L
}
