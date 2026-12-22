package app.fastgrab.core

import app.fastgrab.engine.Format
import app.fastgrab.engine.Formats
import app.fastgrab.engine.Http
import app.fastgrab.engine.Link
import app.fastgrab.engine.Links
import app.fastgrab.engine.MediaInfo
import app.fastgrab.engine.Unavailable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Reads YouTube and SoundCloud right inside the app, with the NewPipe library. No other program
 * has to start first, which makes it many times faster than yt-dlp on a phone.
 */
object QuickReader {
    private val hosts = listOf("youtube.com", "youtu.be", "soundcloud.com")

    fun canRead(link: String): Boolean {
        val host = Links.host(link)
        return hosts.any { host == it || host.endsWith(".$it") } && Links.isVideoPage(link)
    }

    private val ready by lazy { NewPipe.init(Web) }

    /** Loads the library and opens a connection, so the first link does not have to wait for either. */
    fun warm() {
        ready
        runCatching {
            val connection = Http.open("https://www.youtube.com/generate_204")
            connection.responseCode
            connection.inputStream.close()
        }
    }

    /** Blocks. Throws [Unavailable] when the site itself refuses the video. */
    fun read(link: String): MediaInfo {
        ready
        try {
            val page = NewPipe.getServiceByUrl(link).getStreamExtractor(link)
            page.fetchPage()
            if (page.streamType == StreamType.LIVE_STREAM || page.streamType == StreamType.AUDIO_LIVE_STREAM) {
                throw IOException("Live streams are left to yt-dlp")
            }
            val seconds = page.length
            val formats = formats(page.videoOnlyStreams + page.videoStreams, page.audioStreams, seconds)
            if (formats.isEmpty()) throw IOException("No streams found")
            return MediaInfo(
                title = page.name,
                site = page.service.serviceInfo.name,
                durationSeconds = seconds,
                thumbnail = page.thumbnails.maxByOrNull { it.width }?.url,
                choices = Formats.choices(formats),
                formats = formats,
                reader = NAME,
            )
        } catch (e: PrivateContentException) {
            throw Unavailable("This video is private", e)
        } catch (e: AccountTerminatedException) {
            throw Unavailable("The account behind this video was closed", e)
        } catch (e: PaidContentException) {
            throw Unavailable("This video has to be paid for, so it cannot be downloaded here", e)
        } catch (e: YoutubeMusicPremiumContentException) {
            throw Unavailable("This song is only for YouTube Premium members", e)
        } catch (e: GeographicRestrictionException) {
            throw Unavailable("This video is not available in your country", e)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // Everything else may only mean that the site changed. The backup gets its chance.
            throw IOException("${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    fun formats(videos: List<VideoStream>, sounds: List<AudioStream>, seconds: Long): List<Format> =
        videos.map { video(it, seconds) } + sounds.map { sound(it, seconds) }

    private fun video(stream: VideoStream, seconds: Long): Format {
        val named = stream.getResolution().substringBefore('p').toIntOrNull() ?: 0
        val size = minOf(stream.width, stream.height)
        // "avc1.42001E, mp4a.40.2" names the picture first and the sound second.
        val codecs = stream.codec?.split(',')?.map { it.trim() }.orEmpty()
        return Format(
            resolution = if (size > 0) size else named,
            hasVideo = true,
            hasAudio = !stream.isVideoOnly(),
            videoCodec = codecs.firstOrNull(),
            audioCodec = if (stream.isVideoOnly()) "none" else codecs.getOrNull(1),
            extension = stream.format?.getSuffix(),
            bitrate = stream.bitrate / 1000.0,
            bytes = bytes(stream, stream.bitrate.toLong(), seconds),
            link = link(stream),
        )
    }

    private fun sound(stream: AudioStream, seconds: Long): Format {
        val bitrate = maxOf(stream.averageBitrate * 1000L, 0)
        val extension = stream.format?.getSuffix()
        return Format(
            resolution = 0,
            hasVideo = false,
            hasAudio = true,
            videoCodec = "none",
            audioCodec = stream.codec?.takeIf { it.isNotBlank() }
                ?: when (extension) { "m4a" -> "mp4a"; "webm" -> "opus"; else -> extension },
            extension = extension,
            bitrate = bitrate / 1000.0,
            bytes = bytes(stream, bitrate, seconds),
            // The original language first, dubbed versions and descriptions for the blind last.
            preference = when (stream.audioTrackType) {
                AudioTrackType.ORIGINAL -> 10
                null -> 5
                else -> -5
            } - if (stream.itagItem?.isDrc() == true) 1 else 0,
            link = link(stream),
        )
    }

    private fun bytes(stream: Stream, bitsPerSecond: Long, seconds: Long): Long =
        stream.itagItem?.contentLength?.takeIf { it > 0 }
            ?: (bitsPerSecond / 8 * seconds).takeIf { it > 0 } ?: -1

    /** Only whole files. Playlists of small fragments are left to yt-dlp. */
    private fun link(stream: Stream): Link? {
        if (!stream.isUrl || stream.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return null
        val url = stream.content
        val headers = if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) {
            mapOf("User-Agent" to YoutubeParsingHelper.getVisionOsUserAgent(null))
        } else {
            emptyMap()
        }
        return Link(url, headers)
    }

    /**
     * True when nothing is missing from the list. Music sites often send only small fragments, which yt-dlp
     * downloads later, but their list is right. On YouTube missing addresses mean that better ones exist.
     */
    fun isComplete(link: String, info: MediaInfo): Boolean =
        Formats.isGood(info) || ("soundcloud.com" in Links.host(link) && info.formats.any { it.hasAudio })

    const val NAME = "quick reader"

    /** The library's way to the internet. */
    private object Web : Downloader() {
        override fun execute(request: Request): Response {
            val connection = URL(request.url()).openConnection() as HttpURLConnection
            connection.requestMethod = request.httpMethod()
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
            connection.setRequestProperty("User-Agent", AGENT)
            for ((name, values) in request.headers()) {
                values.forEachIndexed { index, value ->
                    if (index == 0) connection.setRequestProperty(name, value) else connection.addRequestProperty(name, value)
                }
            }
            request.dataToSend()?.let { body ->
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code == 429) throw ReCaptchaException("The site asks for a break", request.url())
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }
            val headers = connection.headerFields.filterKeys { it != null }
            return Response(code, connection.responseMessage, headers, text, connection.url.toString())
        }

        private const val TIMEOUT = 8000
        private const val AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }
}
