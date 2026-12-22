package app.fastgrab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ParsingTest {
    @Test fun findsLinksInSharedText() {
        assertEquals("https://youtu.be/abc?si=1", Links.find("Watch this! https://youtu.be/abc?si=1"))
        assertEquals("https://fb.watch/xyz/", Links.find("(https://fb.watch/xyz/)."))
        assertEquals("magnet:?xt=urn:btih:AA&dn=A", Links.find(" magnet:?xt=urn:btih:AA&dn=A "))
        assertEquals("https://www.youtube.com/watch?v=1", Links.find("www.youtube.com/watch?v=1"))
        assertNull(Links.find("hello there"))
        assertNull(Links.find("file:///data/data/secret"))
        assertNull(Links.find(""))
    }

    @Test fun sortsLinksByKind() {
        assertEquals(LinkKind.TORRENT, Links.kindOf("magnet:?xt=urn:btih:AA"))
        assertEquals(LinkKind.TORRENT, Links.kindOf("https://x.org/linux.torrent?x=1"))
        assertEquals(LinkKind.MEDIA, Links.kindOf("https://m.youtube.com/watch?v=1"))
        assertEquals(LinkKind.MEDIA, Links.kindOf("https://web.facebook.com/share/v/1"))
        assertEquals(LinkKind.MEDIA, Links.kindOf("https://x.com/a/status/1"))
        assertEquals(LinkKind.UNKNOWN, Links.kindOf("https://netflix.com/a"))
        assertEquals(LinkKind.UNKNOWN, Links.kindOf("https://youtube.com.evil.io/a"))
        assertTrue(Links.isPage("text/html"))
        assertFalse(Links.isPage("video/mp4"))
        assertEquals("My File", Links.magnetName("magnet:?xt=1&dn=My+File&tr=x"))
    }

    @Test fun makesSafeNames() {
        assertEquals("_.._etc_passwd", FileNames.sanitize("/../etc/passwd"))
        assertEquals("a_b_.mp4", FileNames.sanitize("a:b?.mp4"))
        assertEquals("download", FileNames.sanitize(".."))
        val long = FileNames.sanitize("গ".repeat(300) + ".mp4")
        assertTrue(long.toByteArray().size <= 150 && long.endsWith(".mp4"))
        val emoji = FileNames.sanitize("😀".repeat(100) + ".mp4")
        assertEquals("😀".repeat(36) + ".mp4", emoji)
        assertEquals("a b.zip", FileNames.fromResponse(null, "https://x.io/d/a%20b.zip?k=/v", null))
        assertEquals("c++.txt", FileNames.fromResponse(null, "https://x.io/c++.txt", null))
        assertEquals("photo.jpg", FileNames.fromResponse(null, "https://x.io/photo", "image/jpeg"))
        assertEquals("download", FileNames.fromResponse(null, "https://x.io", null))
        assertEquals("গ.txt", FileNames.fromDisposition(
            "attachment; filename=\"" + String("গ.txt".toByteArray(), Charsets.ISO_8859_1) + "\""))
        assertEquals("plain.txt", FileNames.fromDisposition("inline; filename=plain.txt; size=3"))
    }

    @Test fun listsQualities() {
        val info = Formats.parse(
            """{"title":"Clip","extractor_key":"Youtube","duration":100,"thumbnail":null,"formats":[
            {"ext":"mhtml","vcodec":"none","acodec":"none","width":48,"height":27},
            {"ext":"m4a","vcodec":"none","acodec":"mp4a.40.2","tbr":128,"filesize":1600000},
            {"ext":"webm","vcodec":"none","acodec":"opus","tbr":140,"filesize":1800000},
            {"ext":"mp4","vcodec":"avc1.4d401f","acodec":"none","width":1280,"height":720,"tbr":1000,"filesize":10000000},
            {"ext":"webm","vcodec":"vp9","acodec":"none","width":1280,"height":720,"tbr":1500,"filesize":15000000},
            {"ext":"mp4","vcodec":"avc1","acodec":"none","width":1080,"height":1920,"tbr":2000,"filesize":null},
            {"ext":"mp4","vcodec":"avc1.42001E","acodec":"mp4a","width":640,"height":360,"filesize_approx":5000000}]}""")
        assertEquals("Clip", info.title)
        assertNull(info.thumbnail)
        val video = info.choices.filter { it.type == Choice.Type.VIDEO }
        assertEquals(listOf(1080, 720, 360), video.map { it.resolution })
        assertEquals(listOf(26_600_000L, 11_600_000L, 5_000_000L), video.map { it.bytes })
        assertEquals(1_600_000L, info.choices.first { it.type == Choice.Type.M4A }.bytes)
        assertEquals(Choice.Type.MP3, info.choices.last().type)
    }

    private val youtube = """{"title":"Clip","formats":[
        {"format_id":"140","ext":"m4a","vcodec":"none","acodec":"mp4a.40.2","tbr":128,"filesize":100,"language_preference":10,"protocol":"https","url":"https://a/140","http_headers":{"User-Agent":"UA","Accept-Encoding":"br"}},
        {"format_id":"140-dub","ext":"m4a","vcodec":"none","acodec":"mp4a.40.2","tbr":140,"language_preference":-1,"protocol":"https","url":"https://a/dub"},
        {"format_id":"140-drc","ext":"m4a","vcodec":"none","acodec":"mp4a.40.2","tbr":129,"language_preference":10,"protocol":"https","url":"https://a/drc"},
        {"format_id":"136","ext":"mp4","vcodec":"avc1","acodec":"none","width":1280,"height":720,"tbr":900,"protocol":"https","url":"https://a/136"},
        {"format_id":"247","ext":"webm","vcodec":"vp9","acodec":"none","width":1280,"height":720,"tbr":1200,"protocol":"https","url":"https://a/247"},
        {"format_id":"400","ext":"mp4","vcodec":"av01.0","acodec":"none","width":2560,"height":1440,"tbr":4000,"protocol":"https","url":"https://a/400"},
        {"format_id":"300","ext":"mp4","vcodec":"avc1","acodec":"mp4a","width":640,"height":360,"tbr":500,"protocol":"m3u8_native","url":"https://a/300"}]}"""

    @Test fun plansDirectDownloads() {
        val formats = Formats.parse(youtube).formats
        fun urls(type: Choice.Type, res: Int = 0) = Formats.plan(formats, type, res)?.streams?.map { it.link!!.url }
        assertEquals(listOf("https://a/136", "https://a/140"), urls(Choice.Type.VIDEO, 720))
        assertEquals(listOf("https://a/136", "https://a/140"), urls(Choice.Type.VIDEO, 1080))
        assertEquals(listOf("https://a/400", "https://a/140"), urls(Choice.Type.VIDEO))
        assertEquals("fragments are left to yt-dlp", null, urls(Choice.Type.VIDEO, 360))
        assertEquals(listOf("https://a/140"), urls(Choice.Type.MP3))
        assertEquals(mapOf("User-Agent" to "UA"), Formats.plan(formats, Choice.Type.M4A, 0)!!.streams[0].link!!.headers)

        val simple = Formats.parse("""{"title":"x","formats":[{"ext":"mp4","height":720,"url":"https://b/hd","filesize":9},
            {"ext":"mp4","height":360,"url":"https://b/sd","filesize":4}]}""").formats
        assertEquals("https://b/hd", Formats.plan(simple, Choice.Type.VIDEO, 720)!!.streams.single().link!!.url)
        assertEquals("https://b/sd", Formats.plan(simple, Choice.Type.MP3, 0)!!.streams.single().link!!.url)
    }

    @Test fun knowsWhatIsLeftToDoAfterwards() {
        val formats = Formats.parse(youtube).formats
        fun finish(type: Choice.Type, res: Int = 0) = Formats.finish(Formats.plan(formats, type, res)!!, type)
        assertEquals("mp4", finish(Choice.Type.VIDEO, 720).extension)
        assertTrue(finish(Choice.Type.VIDEO, 720).arguments.containsAll(listOf("1:a:0", "copy")))
        assertTrue("copy" in finish(Choice.Type.M4A).arguments)
        assertTrue("libmp3lame" in finish(Choice.Type.MP3).arguments)
        val whole = Plan(listOf(Format(720, hasVideo = true, hasAudio = true, extension = "mp4", link = Link("https://x"))))
        assertTrue("a complete video needs no work", Formats.finish(whole, Choice.Type.VIDEO).arguments.isEmpty())
    }

    @Test fun picksTheNearestQuality() {
        val real = listOf(720, 360).map { Choice(Choice.Type.VIDEO, it) } + Choice(Choice.Type.MP3)
        assertEquals(720, Formats.nearest(real, Choice(Choice.Type.VIDEO, 1080)).resolution)
        assertEquals(360, Formats.nearest(real, Choice(Choice.Type.VIDEO, 480)).resolution)
        assertEquals(360, Formats.nearest(real, Choice(Choice.Type.VIDEO, 240)).resolution)
        assertEquals(Choice.Type.MP3, Formats.nearest(real, Choice(Choice.Type.MP3)).type)
        assertEquals(720, Formats.nearest(real, Choice(Choice.Type.M4A)).resolution)
    }

    @Test fun offersAShortListFirst() {
        val all = listOf(2160, 1440, 1080, 720, 480, 360, 240, 144).map { Choice(Choice.Type.VIDEO, it) } +
            Choice(Choice.Type.M4A) + Choice(Choice.Type.MP3)
        fun names(last: Choice) = Formats.shortList(all, last).map { if (it.type == Choice.Type.VIDEO) "${it.resolution}" else "${it.type}" }
        assertEquals(listOf("1080", "360", "M4A", "MP3"), names(Choice(Choice.Type.MP3)))
        assertEquals(listOf("1080", "720", "360", "M4A", "MP3"), names(Choice(Choice.Type.VIDEO, 720)))
        val few = listOf(Choice(Choice.Type.VIDEO, 240), Choice(Choice.Type.MP3))
        assertEquals(few, Formats.shortList(few, Choice(Choice.Type.VIDEO, 720)))
    }

    @Test fun knowsWhenAnAnswerIsGoodEnough() {
        assertTrue(Formats.isGood(Formats.parse(youtube)))
        assertFalse("only a tiny picture", Formats.isGood(Formats.parse("""{"title":"x","formats":[
            {"height":144,"width":256,"vcodec":"avc1","acodec":"mp4a","url":"https://a","protocol":"https"}]}""")))
        assertTrue("a song has no picture", Formats.isGood(Formats.parse("""{"title":"x","formats":[
            {"vcodec":"none","acodec":"mp3","ext":"mp3","url":"https://a","protocol":"https"}]}""")))
    }

    @Test fun tellsVideosFromFeeds() {
        for (video in listOf(
            "https://m.youtube.com/watch?app=desktop&v=abcdefghijk", "https://youtube.com/shorts/abcdefghijk", "https://youtu.be/abc",
            "https://www.facebook.com/watch/?v=123", "https://m.facebook.com/reel/123", "https://facebook.com/share/v/x/",
            "https://www.instagram.com/reel/abc/", "https://www.tiktok.com/@a/video/12", "https://vt.tiktok.com/ZS1/",
            "https://x.com/a/status/12", "https://vimeo.com/123", "https://example.org/clip",
        )) assertTrue(video, Links.isVideoPage(video))
        for (feed in listOf(
            "https://m.youtube.com/", "https://m.youtube.com/results?search_query=a", "https://www.facebook.com/", "https://m.facebook.com/watch/",
            "https://www.instagram.com/someone/", "https://www.tiktok.com/@a", "https://x.com/home", "https://vimeo.com/watch", "https://example.org/",
        )) assertFalse(feed, Links.isVideoPage(feed))
        assertEquals("https://m.youtube.com/results?search_query=bangla+song", Links.searchAddress(" bangla song "))
        assertEquals("https://youtu.be/abc", Links.searchAddress("https://youtu.be/abc"))
    }

    @Test fun opensAnyWebsite() {
        assertEquals("https://prothomalo.com", Links.webAddress(" prothomalo.com "))
        assertEquals("https://bbc.com/news?a=1", Links.webAddress("bbc.com/news?a=1"))
        assertEquals("https://example.org:8443/x", Links.webAddress("example.org:8443/x"))
        assertEquals("http://192.168.0.1:8080/", Links.webAddress("192.168.0.1:8080/"))
        assertEquals("http://old.example.org/", Links.webAddress("http://old.example.org/"))
        assertEquals("https://www.google.com/search?q=horror+story", Links.webAddress("horror story"))
        // Nothing but websites may be opened from here.
        assertTrue(Links.webAddress("javascript:alert(1)").startsWith("https://www.google.com/"))
        assertTrue(Links.webAddress("file:///data/data/secret").startsWith("https://www.google.com/"))
        assertFalse(Links.isVideoPage("https://www.google.com/search?q=a"))
    }

    @Test fun tellsWebsitesFromDownloads() {
        for (site in listOf("bbc.com", "bbc.com/news", "https://bbc.com/", "youtube.com", "https://m.youtube.com/")) {
            assertTrue(site, Links.isWebsite(site))
        }
        val downloads = listOf(
            "https://example.org/video/12", "example.org/film.mp4", "youtu.be/abc", "https://www.youtube.com/watch?v=abc",
            "magnet:?xt=urn:btih:AA", "horror story",
        )
        for (link in downloads) assertFalse(link, Links.isWebsite(link))
    }

    @Test fun showsAPictureBeforeAskingAnyone() {
        assertEquals("https://i.ytimg.com/vi/aqz-KE-bpKQ/hqdefault.jpg", Previews.instant("https://m.youtube.com/watch?app=m&v=aqz-KE-bpKQ").thumbnail)
        assertEquals("https://i.ytimg.com/vi/aqz-KE-bpKQ/hqdefault.jpg", Previews.instant("https://youtu.be/aqz-KE-bpKQ?si=x").thumbnail)
        assertNull(Previews.instant("https://vimeo.com/1").thumbnail)
    }

    @Test fun readsPostsWithOneVideoAndMissingDetails() {
        val info = Formats.parse(
            """{"_type":"playlist","title":"Post","entries":[{"title":"Reel","formats":[
            {"format_id":"hd","ext":"mp4","url":"x"},{"format_id":"sd","ext":"mp4","url":"y"}]}]}""")
        assertEquals("Reel", info.title)
        assertEquals(listOf(Choice.Type.VIDEO, Choice.Type.M4A, Choice.Type.MP3), info.choices.map { it.type })
        assertEquals(0, info.choices[0].resolution)
        assertEquals(1, Formats.parse("""{"title":"x"}""").choices.count { it.type == Choice.Type.VIDEO })
    }

    @Test fun refusesProtectedVideo() {
        try {
            Formats.parse("""{"title":"x","formats":[{"vcodec":"avc1","acodec":"none","has_drm":true}]}""")
            fail("expected an error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("protected"))
        }
    }

    @Test fun addsUpVideoAndSound() {
        val out = YtDlpOutput(expectedTotal = 1100)
        assertEquals(Stage.CONNECTING, out.progress.stage)
        out.accept("[youtube] abc: Downloading webpage")
        out.accept("FGPROGRESS|500|1000|NA|250.5")
        assertEquals(500L, out.progress.downloaded)
        assertEquals(1100L, out.progress.total)
        assertEquals(250L, out.progress.speed)
        out.accept("FGPROGRESS|1000|1000|NA|NA")
        out.accept("FGPROGRESS|10|NA|120.7|50")
        assertEquals(1010L, out.progress.downloaded)
        assertEquals(1120L, out.progress.total)
        out.accept("[Merger] Merging formats into \"x.mp4\"")
        assertEquals(Stage.FINISHING, out.progress.stage)
        out.accept("FGPATH|/sdcard/a | b.mp4")
        assertEquals("/sdcard/a | b.mp4", out.filePath)
    }

    @Test fun explainsErrors() {
        assertEquals("This video is private", YtDlpOutput.explain("WARNING: x\nERROR: [youtube] a1: Private video. Sign in"))
        assertEquals("No video found at this link", YtDlpOutput.explain("ERROR: Unsupported URL: https://x.io"))
        assertEquals("Video unavailable", YtDlpOutput.explain("ERROR: [youtube] a1: Video unavailable"))
        assertTrue(YtDlpOutput.explain(null).isNotEmpty())
    }

    @Test fun readsTorrentStatus() {
        val out = Aria2Output()
        out.accept("[#2089b0 0B/0B CN:0 SD:0 DL:0B]")
        assertEquals(Stage.CONNECTING, out.progress.stage)
        out.accept("FILE: [MEMORY][METADATA]ubuntu")
        out.accept("FILE: /sdcard/Download/ubuntu/a.iso (3more)")
        out.accept("[#2089b0 1.5GiB/3.0GiB(50%) CN:44 SD:12 DL:2.0MiB UL:10KiB(1MiB) ETA:12m]")
        assertEquals(1_610_612_736L, out.progress.downloaded)
        assertEquals(3_221_225_472L, out.progress.total)
        assertEquals(2_097_152L, out.progress.speed)
        assertEquals("a.iso", out.progress.title)
        assertEquals(Stage.DOWNLOADING, out.progress.stage)
        out.accept("[#2089b0 SEED(0.0) 3.0GiB/3.0GiB(100%) CN:1]")
        assertEquals(3_221_225_472L, out.progress.downloaded)
    }
}
