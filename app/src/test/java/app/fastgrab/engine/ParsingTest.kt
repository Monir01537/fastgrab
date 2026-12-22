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
