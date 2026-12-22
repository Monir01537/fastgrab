package app.fastgrab.engine

import app.fastgrab.BadServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PageMediaTest {
    private val server = BadServer(ByteArray(10))

    @After fun tearDown() = server.close()

    private val none: (Candidate) -> MediaInfo = { throw IllegalStateException("not needed") }
    private fun file(path: String, playing: Boolean = false) = Candidate(server.url + path, Candidate.Kind.FILE, playing = playing)
    private fun stream(path: String) = Candidate(server.url + path, Candidate.Kind.HLS)

    private fun list(vararg lines: String) = (listOf("#EXTM3U") + lines).joinToString("\n").toByteArray()
    private fun pieces(seconds: Int) = list("#EXTINF:$seconds.0,", "a.ts", "#EXT-X-ENDLIST")

    @Test fun recognizesWhatAPlayerAsksFor() {
        val kind = MediaSniffer.Companion::kindOf
        assertEquals(Candidate.Kind.HLS, kind("https://a.example/x/master.m3u8?token=1", emptyMap()))
        assertEquals(Candidate.Kind.DASH, kind("https://a.example/x/film.mpd", emptyMap()))
        assertEquals(Candidate.Kind.FILE, kind("https://a.example/film.MP4#t=1", emptyMap()))
        assertEquals(Candidate.Kind.FILE, kind("https://a.example/get?id=7", mapOf("Range" to "bytes=0-")))
        assertEquals(Candidate.Kind.FILE, kind("https://a.example/get/7", mapOf("Accept-Encoding" to "identity;q=1, *;q=0")))
        assertNull(kind("https://a.example/get?id=7", emptyMap()))
        assertNull(kind("https://a.example/seg-1.ts", mapOf("Range" to "bytes=0-")))
        assertNull(kind("https://a.example/player.html?file=https://b.example/a.m3u8", emptyMap()))
        assertNull(kind("https://film.mp4", emptyMap()))
        assertNull(kind("blob:https://a.example/1", emptyMap()))
    }

    @Test fun remembersOnlyTheCurrentPage() {
        val sniffer = MediaSniffer()
        assertEquals(1, sniffer.see("https://a.example/1.mp4", mapOf("Referer" to "https://a.example/", "Range" to "bytes=0-")))
        assertEquals(1, sniffer.see("https://a.example/1.mp4", emptyMap()))
        assertEquals(1, sniffer.see("https://a.example/logo.png", emptyMap()))
        assertEquals(mapOf("Referer" to "https://a.example/"), sniffer.all().single().headers)
        assertEquals("a player can be faster than the address", 1, sniffer.clear(youngerThanMs = 5000))
        assertEquals(0, sniffer.clear())
    }

    @Test fun readsTheListsOfAStream() {
        val main = HlsList.parse(
            """#EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Main, loud",URI="sound/list.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2"
            720/list.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.2"
            /sound.m3u8?x=1""".trimIndent(),
            "https://a.example/v/master.m3u8?t=1",
        )!!
        assertEquals(listOf(720, 0), main.variants.map { it.height })
        assertEquals(listOf(true, false), main.variants.map { it.hasVideo })
        assertEquals("https://a.example/v/720/list.m3u8", main.variants[0].url)
        assertEquals("https://a.example/sound.m3u8?x=1", main.variants[1].url)
        assertTrue("https://a.example/v/sound/list.m3u8" in main.children)

        fun read(text: String) = HlsList.parse(text, "https://a.example/a.m3u8")!!
        assertEquals(9.5, read(String(list("#EXTINF:5.5,", "a.ts", "#EXTINF:4,x", "b.ts", "#EXT-X-ENDLIST"))).seconds, 0.01)
        assertTrue(read(String(list("#EXTINF:4,", "a.ts"))).live)
        assertTrue(!read(String(list("#EXT-X-KEY:METHOD=AES-128,URI=\"k\"", "#EXTINF:4,", "a.ts"))).locked)
        assertTrue(read(String(list("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://1\",KEYFORMAT=\"com.apple.streamingkeydelivery\"", "a.ts"))).locked)
        assertNull(HlsList.parse("<html>", "https://a.example/a.m3u8"))
    }

    /** An advertisement, the film with its lists, and small sounds: the film comes first and only once. */
    @Test fun putsTheRealVideoFirst() {
        server.files["/ad.mp4"] = ByteArray(900_000)
        server.files["/click.mp3"] = ByteArray(4_000)
        server.files["/film/master.m3u8"] = list(
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360", "360.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080", "1080.m3u8",
        )
        server.files["/film/360.m3u8"] = pieces(600)
        server.files["/film/1080.m3u8"] = pieces(600)
        server.files["/ad.m3u8"] = pieces(15)
        val page = PageMedia(
            server.url + "/page", " The film ", "https://a.example/p.jpg",
            candidates = listOf(file("/ad.mp4"), stream("/ad.m3u8"), file("/click.mp3"), stream("/film/master.m3u8"),
                stream("/film/1080.m3u8"), file("/missing")),
        )
        val videos = PageProbe.videos(page, none)
        assertEquals(listOf("master.m3u8", "ad.m3u8", "ad.mp4"), videos.map { it.candidate.url.substringAfterLast('/') })
        val film = videos[0].info
        assertEquals("The film", film.title)
        assertEquals(600L, film.durationSeconds)
        assertEquals(listOf(1080, 360, 0, 0), film.choices.map { it.resolution })
        assertEquals(300_000_000L, film.choices[0].bytes)
        assertNull("streams go through yt-dlp", Formats.plan(film.formats, Choice.Type.VIDEO, 1080))
    }

    @Test fun trustsThePlayerOnThePage() {
        server.files["/long.m3u8"] = pieces(5000)
        server.files["/wanted.m3u8"] = pieces(120)
        server.files["/clip"] = ByteArray(200_000)
        server.types["/clip"] = "video/mp4"
        val streams = listOf(stream("/long.m3u8"), stream("/wanted.m3u8"))
        val byLength = PageProbe.videos(PageMedia(server.url, "A", seconds = 121.0, candidates = streams), none)
        assertTrue(byLength.first().candidate.url.endsWith("/wanted.m3u8"))

        val named = PageMedia(server.url, "A", seconds = 30.0, height = 720, candidates = streams + file("/clip", playing = true))
        val first = PageProbe.videos(named, none).first()
        assertTrue(first.candidate.url.endsWith("/clip"))
        assertEquals(720, first.info.choices.first().resolution)
        val plan = Formats.plan(first.info.formats, Choice.Type.VIDEO, 720)!!
        assertEquals("mp4", Formats.finish(plan, Choice.Type.VIDEO).extension)
    }

    @Test fun bringsPictureAndSoundTogether() {
        fun resource(name: String) = javaClass.getResourceAsStream("/join/$name")!!.use { it.readBytes() }
        val padding = ByteArray(70_000)
        server.files["/v1.mp4"] = resource("picture.mp4") + padding
        server.files["/a1.mp4"] = resource("sound.m4a") + padding
        assertEquals(setOf("vide"), PageProbe.tracks(resource("picture.mp4")))
        assertEquals(setOf("soun"), PageProbe.tracks(resource("sound.m4a")))
        assertNull(PageProbe.tracks(resource("sound.m4a").copyOf(200)))
        val video = PageProbe.videos(PageMedia(server.url, "A", height = 720, candidates = listOf(file("/a1.mp4"), file("/v1.mp4"))), none).single()
        val plan = Formats.plan(video.info.formats, Choice.Type.VIDEO, 720)!!
        assertEquals(listOf("/v1.mp4", "/a1.mp4"), plan.streams.map { it.link!!.url.removePrefix(server.url) })
        assertEquals("mp4", Formats.finish(plan, Choice.Type.VIDEO).extension)
    }

    @Test fun sendsWhatThePageSent() {
        server.files["/v.mp4"] = ByteArray(200_000)
        server.guards["/v.mp4"] = { it["referer"] == "https://site.example/" && it["cookie"] == "a=1" }
        val open = Candidate(server.url + "/v.mp4", Candidate.Kind.FILE)
        assertEquals(0, PageProbe.videos(PageMedia(server.url, candidates = listOf(open)), none).size)
        val allowed = open.copy(headers = mapOf("Referer" to "https://site.example/", "Cookie" to "a=1"))
        assertEquals(1, PageProbe.videos(PageMedia(server.url, candidates = listOf(allowed)), none).size)
    }

    @Test fun saysWhyAVideoCannotBeSaved() {
        server.files["/live.m3u8"] = list("#EXTINF:4,", "a.ts")
        server.files["/locked.m3u8"] = list("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"x\"", "#EXTINF:4,", "a.ts", "#EXT-X-ENDLIST")
        for ((path, word) in listOf("/live.m3u8" to "live", "/locked.m3u8" to "protected")) {
            try {
                PageProbe.videos(PageMedia(server.url, candidates = listOf(stream(path))), none)
                fail("expected a reason")
            } catch (e: PageProbe.CannotSave) {
                assertTrue(e.message!!, word in e.message!!)
            }
        }
    }
}
