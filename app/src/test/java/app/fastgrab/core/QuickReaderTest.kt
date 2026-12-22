package app.fastgrab.core

import app.fastgrab.engine.Choice
import app.fastgrab.engine.Formats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.VideoStream

class QuickReaderTest {
    private fun video(resolution: String, url: String, only: Boolean = true, format: MediaFormat = MediaFormat.MPEG_4) =
        VideoStream.Builder().setId(url).setContent(url, true).setMediaFormat(format)
            .setIsVideoOnly(only).setResolution(resolution).build()

    private fun audio(url: String, kbps: Int, type: AudioTrackType? = null, delivery: DeliveryMethod = DeliveryMethod.PROGRESSIVE_HTTP) =
        AudioStream.Builder().setId(url).setContent(url, true).setMediaFormat(MediaFormat.M4A)
            .setAverageBitrate(kbps).setAudioTrackType(type).setDeliveryMethod(delivery).build()

    @Test fun readsOnlySingleVideos() {
        assertTrue(QuickReader.canRead("https://youtu.be/aqz-KE-bpKQ?si=1"))
        assertTrue(QuickReader.canRead("https://m.youtube.com/watch?v=aqz-KE-bpKQ"))
        assertTrue(QuickReader.canRead("https://www.youtube.com/shorts/aqz-KE-bpKQ"))
        assertTrue(QuickReader.canRead("https://soundcloud.com/forss/flickermood"))
        assertFalse(QuickReader.canRead("https://www.youtube.com/"))
        assertFalse(QuickReader.canRead("https://www.facebook.com/reel/1"))
        assertFalse(QuickReader.canRead("https://youtube.com.example.org/watch?v=aqz-KE-bpKQ"))
    }

    @Test fun turnsStreamsIntoChoicesAndAPlan() {
        val formats = QuickReader.formats(
            listOf(video("1080p60", "https://a/1080"), video("720p", "https://a/720"), video("360p", "https://a/360", only = false)),
            listOf(
                audio("https://a/dub", 160, AudioTrackType.DUBBED), audio("https://a/original", 128, AudioTrackType.ORIGINAL),
                audio("https://a/parts", 256, AudioTrackType.ORIGINAL, DeliveryMethod.HLS),
            ),
            seconds = 100,
        )
        assertEquals(listOf(1080, 720, 360, 0, 0), Formats.choices(formats).map { it.resolution })
        val plan = Formats.plan(formats, Choice.Type.VIDEO, 1080)!!
        assertEquals(listOf("https://a/1080", "https://a/original"), plan.streams.map { it.link!!.url })
        assertEquals(1, Formats.plan(formats, Choice.Type.VIDEO, 360)!!.streams.size)
        assertEquals(1_600_000L, Formats.plan(formats, Choice.Type.M4A, 0)!!.streams.single().bytes)
        assertTrue("copy" in Formats.finish(Formats.plan(formats, Choice.Type.M4A, 0)!!, Choice.Type.M4A).arguments)
    }
}
