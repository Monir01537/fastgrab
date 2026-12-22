package app.fastgrab.engine

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Mp4JoinTest {
    private val dir: File = Files.createTempDirectory("fg").toFile()
    private val picture = resource("picture.mp4")
    private val sound = resource("sound.m4a")
    private val first = File(dir, "first").apply { writeBytes(picture) }
    private val second = File(dir, "second").apply { writeBytes(sound) }

    private fun resource(name: String) = javaClass.getResourceAsStream("/join/$name")!!.use { it.readBytes() }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    private fun join() = Mp4Join.join(first, second, "A film")

    /** The frames a player finds in each track of a finished file, read from its index. */
    private fun frames(file: ByteArray): List<List<ByteArray>> {
        val data = ByteBuffer.wrap(file)
        fun boxes(from: Int, to: Int): List<Triple<String, Int, Int>> {
            val result = ArrayList<Triple<String, Int, Int>>()
            var at = from
            while (at < to) {
                val size = data.getInt(at)
                assertTrue("box at $at has size $size", size >= 8 && at + size <= to)
                result += Triple(String(file, at + 4, 4, Charsets.ISO_8859_1), at + 8, at + size)
                at += size
            }
            return result
        }
        val top = boxes(0, file.size)
        assertEquals(listOf("ftyp", "mdat", "moov"), top.map { it.first })
        return boxes(top[2].second, top[2].third).filter { it.first == "trak" }.map { track ->
            fun child(box: Triple<String, Int, Int>, name: String) = boxes(box.second, box.third).single { it.first == name }
            val tables = child(child(child(track, "mdia"), "minf"), "stbl")
            val sizes = child(tables, "stsz").second
            val chunks = child(tables, "stco").second
            val groups = child(tables, "stsc").second
            val perChunk = IntArray(data.getInt(chunks + 4))
            for (group in 0 until data.getInt(groups + 4)) {
                for (chunk in data.getInt(groups + 8 + group * 12) - 1 until perChunk.size) {
                    perChunk[chunk] = data.getInt(groups + 12 + group * 12)
                }
            }
            val found = ArrayList<ByteArray>()
            perChunk.forEachIndexed { chunk, count ->
                var at = data.getInt(chunks + 8 + chunk * 4)
                repeat(count) {
                    val size = data.getInt(sizes + 12 + found.size * 4)
                    found += file.copyOfRange(at, at + size)
                    at += size
                }
            }
            assertEquals(data.getInt(sizes + 8), found.size)
            found
        }
    }

    @Test fun makesOneFileFromPictureAndSound() {
        val info = join()!!
        assertEquals(44_100, info.sampleRate)
        assertEquals(4.0, info.seconds, 0.1)
        val result = first.readBytes()
        val (video, audio) = frames(result)
        assertEquals(40, video.size)
        assertEquals(174, audio.size)
        // The picture was not moved, so its bytes are where they were.
        assertArrayEquals(picture.copyOfRange(2000, picture.size), result.copyOfRange(2000, picture.size))
        assertArrayEquals(sound, result.copyOfRange(picture.size, picture.size + sound.size))
        // Compared with FFmpeg frame by frame when this test was written.
        assertEquals(CHECKED, MessageDigest.getInstance("SHA-256").digest(result).joinToString("") { "%02x".format(it) })
    }

    @Test fun makesANormalFileFromSoundAlone() {
        val info = Mp4Join.join(second, null, "")!!
        assertEquals(44_100, info.sampleRate)
        assertEquals(listOf(174), frames(second.readBytes()).map { it.size })
    }

    /** The recording of a live stream with a hole in it. */
    @Test fun closesGapsWhenAsked() {
        val times = ByteBuffer.wrap(sound)
        // Every fragment says when it starts. Move all but the first by a tenth of a second.
        val text = String(sound, Charsets.ISO_8859_1)
        val places = Regex("tfdt").findAll(text).map { it.range.first + 4 }.drop(1).toList()
        assertTrue(places.size > 1)
        for (at in places) {
            if (times.get(at).toInt() == 1) times.putLong(at + 4, times.getLong(at + 4) + 4410)
            else times.putInt(at + 4, times.getInt(at + 4) + 4410)
        }
        second.writeBytes(sound)
        val kept = Mp4Join.join(second, null, "")!!
        assertTrue(!kept.even)
        assertEquals(4.1, kept.seconds, 0.06)
        assertTrue("the same when looked at again", !Mp4Join.join(second, null, "")!!.even)

        second.writeBytes(sound)
        val closed = Mp4Join.join(second, null, "", evenly = true)!!
        assertTrue(closed.even)
        assertEquals(174 * 1024 / 44_100.0, closed.seconds, 0.001)
        assertTrue(Mp4Join.join(second, null, "")!!.even)
        assertEquals(listOf(174), frames(second.readBytes()).map { it.size })
    }

    @Test fun continuesAfterBeingInterruptedAnywhere() {
        join()
        val expected = first.readBytes()
        // Everything that is added stands behind the picture, and the start changes last.
        for (length in listOf(1, 7, 8, 30, 700, sound.size - 1, sound.size, sound.size + 5, sound.size + 900, expected.size - picture.size)) {
            first.writeBytes(picture + expected.copyOfRange(picture.size, picture.size + length))
            join()
            assertArrayEquals("stopped after $length bytes", expected, first.readBytes())
        }
        join()
        assertArrayEquals("joined already", expected, first.readBytes())
    }

    @Test fun canBeCancelled() {
        try {
            Mp4Join.join(first, second, "", cancelled = { true })
            fail("expected it to stop")
        } catch (e: TransferCancelled) {
            join()
            assertEquals(2, frames(first.readBytes()).size)
        }
    }

    @Test fun leavesOtherFilesAlone() {
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(5000) { it.toByte() }
        val broken = sound.copyOf(sound.size - 300)
        for ((picture, sound) in listOf(webm to sound, picture to webm, picture to broken, picture to picture, ByteArray(0) to sound)) {
            first.writeBytes(picture)
            second.writeBytes(sound)
            try {
                join()
                fail("expected it to be refused")
            } catch (e: Mp4Join.Unsupported) {
                assertArrayEquals(picture, first.readBytes())
            }
        }
    }

    /** Addresses beyond 4 GB need larger numbers. The file has a hole, so it takes no space. */
    @Test fun worksBeyondFourGigabytes() {
        val gap = 4_500_000_000L
        RandomAccessFile(first, "rw").use {
            it.seek(it.length())
            it.write(ByteBuffer.allocate(16).putInt(1).put("free".toByteArray()).putLong(gap).array())
            it.setLength(picture.size + gap)
        }
        join()
        RandomAccessFile(first, "r").use {
            it.seek(ByteBuffer.wrap(picture).getInt(0).toLong())
            assertEquals(1, it.readInt())
            it.readInt()
            assertEquals(picture.size + gap + sound.size, it.filePointer - 8 + it.readLong())
            val index = ByteArray((it.length() - (picture.size + gap + sound.size)).toInt())
            it.seek(picture.size + gap + sound.size)
            it.readFully(index)
            val text = String(index, Charsets.ISO_8859_1)
            assertTrue("stco" in text && "co64" in text)
            val chunks = ByteBuffer.wrap(index, text.indexOf("co64") + 4, 16)
            chunks.int
            chunks.int
            assertTrue(chunks.long > picture.size + gap)
        }
    }

    private companion object {
        const val CHECKED = "21eb415e1ecc1bf1ebdc462dd422fb8ce68745f14f112f5a1670fb730506dc83"
    }
}
