package app.fastgrab.engine

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Arrays

/**
 * Turns the separate picture and sound files of a video site into one normal MP4 almost at once.
 *
 * Such files consist of hundreds of short fragments, each with a small index of its own. The usual way
 * to join them copies every byte into a new file, which takes minutes for a long video. Here the picture
 * file itself becomes the finished video: the sound is added to its end, followed by one new index
 * that says where every frame is. The picture never moves.
 *
 * It can be stopped at any moment. The start of the file, which decides how it is read, changes last.
 */
object Mp4Join {
    /** This is not the kind of file that can be joined this way. FFmpeg can still do it. */
    class Unsupported(message: String) : IOException(message)

    /** What is known about the sound afterwards. */
    class Sound(
        val sampleRate: Int, val seconds: Double,
        /** True when every frame follows the one before without a gap, so times and samples agree. */
        val even: Boolean,
    )

    /**
     * Turns [first] into a complete MP4, together with the track in [second] when there is one.
     * Returns what is known about the sound, or null when there is none.
     *
     * Recordings of live streams can have small gaps between their frames. With [evenly] the frames
     * of a single sound file move together, which is right when no picture has to match.
     */
    fun join(
        first: File, second: File?, title: String, evenly: Boolean = false, cancelled: () -> Boolean = { false },
    ): Sound? {
        RandomAccessFile(first, "rw").use { file ->
            finished(file, if (second == null) 1 else 2)?.let { return it.sound }
            val main = Source(file).read(evenly && second == null)
            val other = second?.let { RandomAccessFile(it, "r").use { sound -> Source(sound).read(false) } }
            if (other != null && other.isVideo == main.isVideo) throw Unsupported("two tracks of the same kind")
            // Both headers must fit in front of the first frame.
            if (main.chunks[0] < main.headerEnd + 16) throw Unsupported("no room for the new header")

            // A try that was interrupted may have left something at the end.
            file.setLength(main.fileEnd)
            if (second != null) append(second, file, other!!.fileEnd, cancelled)
            if (cancelled()) throw TransferCancelled()
            val dataEnd = main.fileEnd + (other?.fileEnd ?: 0)
            other?.move(main.fileEnd)
            val tracks = listOfNotNull(main, other)
            file.seek(dataEnd)
            Index(tracks, title).bytes().let { file.write(it.data, 0, it.size) }

            // Until here the file still counts as the original. This one small write makes it the new one.
            val start = Bytes(64)
            start.box("ftyp") {
                text("isom")
                int(0x200)
                val brands = ((main.headerEnd - 16) / 4).toInt()
                repeat(brands) { text(BRANDS[it % BRANDS.size]) }
            }
            val size = dataEnd - main.headerEnd
            if (size < 0xFFFFFFFFL) {
                start.int(size.toInt())
                start.text("mdat")
            } else {
                start.int(1)
                start.text("mdat")
                start.long(size)
            }
            file.seek(0)
            file.write(start.data, 0, start.size)
            return tracks.find { !it.isVideo }?.sound()
        }
    }

    private val BRANDS = listOf("isom", "iso2", "avc1", "mp41")

    private class Finished(val sound: Sound?)

    /** Recognizes a file that is complete already, from an earlier try or straight from the site. */
    private fun finished(file: RandomAccessFile, tracks: Int): Finished? {
        var at = 0L
        var index: View? = null
        val length = file.length()
        while (at < length) {
            val box = boxAt(file, at, length) ?: return null
            if (box.end > length || box.type == "moof") return null
            if (box.type == "moov") index = View(file.bytes(box))
            at = box.end
        }
        val moov = index ?: return null
        if (moov.child("mvex") != null) return null
        val found = moov.children().filter { it.type == "trak" }
        if (found.size != tracks) return null
        for (track in found) {
            val media = track.need("mdia")
            if (media.need("hdlr").text(8) != "soun") continue
            val header = media.need("mdhd")
            val long = header.u8(0) == 1
            val scale = header.u32(if (long) 20 else 12)
            val length = if (long) header.i64(24) else header.u32(16)
            val tables = media.need("minf").need("stbl")
            val times = tables.need("stts")
            val runs = Runs()
            for (i in 0 until times.i32(4).coerceAtMost(times.size / 8)) {
                runs.counts += times.i32(8 + i * 8)
                runs.values += times.i32(12 + i * 8)
            }
            if (runs.values.size == 0) return null
            return Finished(Sound(rate(tables.need("stsd")), length.toDouble() / scale, runs.isEven()))
        }
        return Finished(null)
    }

    private fun append(from: File, to: RandomAccessFile, length: Long, cancelled: () -> Boolean) {
        RandomAccessFile(from, "r").use { source ->
            val target = to.channel.position(to.length())
            var done = 0L
            while (done < length) {
                if (cancelled()) throw TransferCancelled()
                val moved = source.channel.transferTo(done, minOf(length - done, 8L * 1024 * 1024), target)
                if (moved <= 0) throw IOException("The sound could not be added")
                done += moved
            }
        }
    }

    /** The sample rate stands in the description of the sound, as a 16.16 number. */
    private fun rate(description: View): Int = (description.u32(8 + 8 + 24) ushr 16).toInt()

    // ---- Reading ------------------------------------------------------------------------

    private class BoxAt(val type: String, val start: Long, val header: Int, val end: Long)

    private fun boxAt(file: RandomAccessFile, at: Long, limit: Long): BoxAt? {
        if (limit - at < 8) return null
        file.seek(at)
        val head = ByteArray(16)
        file.readFully(head, 0, if (limit - at >= 16) 16 else 8)
        val view = View(head)
        val size = view.u32(0)
        val type = view.text(4)
        return when {
            size == 1L -> BoxAt(type, at, 16, at + view.i64(8)).takeIf { it.end >= at + 16 }
            size == 0L -> BoxAt(type, at, 8, limit)
            size < 8 -> null
            else -> BoxAt(type, at, 8, at + size)
        }
    }

    /** The contents of a small box. */
    private fun RandomAccessFile.bytes(box: BoxAt): ByteArray {
        val size = box.end - box.start - box.header
        if (size > MAX_INDEX) throw Unsupported("the index is too large")
        seek(box.start + box.header)
        return ByteArray(size.toInt()).also(::readFully)
    }

    /** A part of a box in memory. */
    private class View(val data: ByteArray, val from: Int = 0, val to: Int = data.size, val type: String = "") {
        val size get() = to - from

        private fun check(at: Int, length: Int): Int {
            if (at < 0 || from + at + length > to) throw Unsupported("a box ends too early")
            return from + at
        }

        fun u8(at: Int): Int = data[check(at, 1)].toInt() and 0xFF
        fun i32(at: Int): Int {
            val i = check(at, 4)
            return (data[i].toInt() and 0xFF shl 24) or (data[i + 1].toInt() and 0xFF shl 16) or
                (data[i + 2].toInt() and 0xFF shl 8) or (data[i + 3].toInt() and 0xFF)
        }
        fun u32(at: Int): Long = i32(at).toLong() and 0xFFFFFFFFL
        fun i64(at: Int): Long = (i32(at).toLong() shl 32) or u32(at + 4)
        fun text(at: Int): String = check(at, 4).let { String(data, it, 4, Charsets.ISO_8859_1) }

        fun children(skip: Int = 0): List<View> {
            val result = ArrayList<View>()
            var at = skip
            while (size - at >= 8) {
                val length = u32(at)
                if (length < 8 || length > size - at) throw Unsupported("a box has an odd size")
                result += View(data, from + at + 8, from + at + length.toInt(), text(at + 4))
                at += length.toInt()
            }
            return result
        }

        fun child(type: String): View? = children().find { it.type == type }
        fun need(type: String): View = child(type) ?: throw Unsupported("$type is missing")
    }

    /** Grows without making an object for every number. Long videos have a million frames. */
    private class Ints {
        var data = IntArray(1024)
        var size = 0
        operator fun plusAssign(value: Int) {
            if (size == data.size) data = Arrays.copyOf(data, size * 2)
            data[size++] = value
        }
        operator fun get(index: Int) = data[index]
    }

    private class Longs {
        var data = LongArray(256)
        var size = 0
        operator fun plusAssign(value: Long) {
            if (size == data.size) data = Arrays.copyOf(data, size * 2)
            data[size++] = value
        }
        operator fun get(index: Int) = data[index]
    }

    /** The same value several times in a row. */
    private class Runs {
        val counts = Ints()
        val values = Ints()
        fun add(value: Int) {
            val last = values.size - 1
            if (last >= 0 && values[last] == value) counts.data[last]++ else {
                counts += 1
                values += value
            }
        }

        /** Changes only the value that was added last. */
        fun changeLast(by: Int) {
            val last = values.size - 1
            val value = values[last] + by
            if (--counts.data[last] == 0) {
                counts.size--
                values.size--
            }
            add(value)
        }

        val lastValue get() = values[values.size - 1]

        /** The value that occurs most often. */
        fun usual(): Int {
            val totals = HashMap<Int, Int>()
            for (i in 0 until values.size) totals[values[i]] = (totals[values[i]] ?: 0) + counts[i]
            return totals.maxBy { it.value }.key
        }

        /** True when all values are the same. The last one may be smaller. */
        fun isEven(): Boolean {
            val usual = usual()
            return (0 until values.size).all {
                values[it] == usual || (it == values.size - 1 && counts[it] == 1 && values[it] < usual)
            }
        }
    }

    /** One track: its descriptions from the original file, and every frame. */
    private class Track(
        val isVideo: Boolean, val headerEnd: Long, val fileEnd: Long,
        val shape: ByteArray, val language: ByteArray, val handler: View, val basics: List<View>, val description: View,
        val timescale: Long,
        /** When the first frame starts on the common clock, in units of [timescale]. */
        val delay: Long,
        val sizes: Ints, val durations: Runs, val offsets: Runs, val keys: Ints,
        val chunks: Longs, val chunkSizes: Ints, val length: Long,
    ) {
        /** Old players only understand positive offsets, so all of them move up by this much. */
        val shift = maxOf(0, -(0 until offsets.values.size).minOf { offsets.values[it] })

        fun move(by: Long) {
            for (i in 0 until chunks.size) chunks.data[i] += by
        }

        fun sound() = Sound(rate(description), length.toDouble() / timescale, durations.isEven())
    }

    private class Source(private val file: RandomAccessFile) {
        private val sizes = Ints()
        private val durations = Runs()
        private val offsets = Runs()
        private val keys = Ints()
        private val chunks = Longs()
        private val chunkSizes = Ints()
        private var clock = -1L
        private var begin = 0L

        private var defaultDuration = 0
        private var defaultSize = 0
        private var defaultFlags = 0

        fun read(evenly: Boolean): Track {
            val length = file.length()
            val head = boxAt(file, 0, length)
            if (head == null || head.type != "ftyp" || head.end !in 16..64 || head.end % 4 != 0L) throw Unsupported("not an MP4")
            var moov: View? = null
            var at = head.end
            while (at < length) {
                val box = boxAt(file, at, length)
                // A second beginning is the sound that an interrupted try has added. The original ends here.
                if (box == null || box.type == "ftyp" || (box.type == "moov" && moov != null)) break
                if (box.end > length) throw Unsupported("the file is not complete")
                when (box.type) {
                    "moov" -> moov = View(file.bytes(box)).also(::defaults)
                    "moof" -> fragment(View(file.bytes(box)), box.start, length, moov ?: throw Unsupported("no index"))
                }
                at = box.end
            }
            if (moov == null || sizes.size == 0) throw Unsupported("no fragments")
            if (evenly) removeGaps()
            return track(moov, head.end, at)
        }

        /** Gives every frame the length that most of them have. */
        private fun removeGaps() {
            val usual = durations.usual()
            for (i in 0 until durations.values.size) durations.values.data[i] = usual
            clock = sizes.size.toLong() * usual
            begin = 0
        }

        private fun defaults(moov: View) {
            val extends = moov.need("mvex").need("trex")
            defaultDuration = extends.i32(12)
            defaultSize = extends.i32(16)
            defaultFlags = extends.i32(20)
        }

        private fun fragment(moof: View, start: Long, limit: Long, moov: View) {
            val tracks = moof.children().filter { it.type == "traf" }
            if (tracks.size != 1 || moov.children().count { it.type == "trak" } != 1) throw Unsupported("more than one track")
            val parts = tracks[0].children()
            val header = parts.find { it.type == "tfhd" } ?: throw Unsupported("tfhd is missing")
            val flags = header.i32(0)
            var at = 8
            var base = start
            if (flags and 0x1 != 0) {
                base = header.i64(at)
                at += 8
            }
            if (flags and 0x2 != 0) {
                if (header.i32(at) != 1) throw Unsupported("several descriptions")
                at += 4
            }
            val duration = if (flags and 0x8 != 0) header.i32(at).also { at += 4 } else defaultDuration
            val size = if (flags and 0x10 != 0) header.i32(at).also { at += 4 } else defaultSize
            val sampleFlags = if (flags and 0x20 != 0) header.i32(at) else defaultFlags

            parts.find { it.type == "tfdt" }?.let { setClock(if (it.u8(0) == 1) it.i64(4) else it.u32(4)) }
            if (clock < 0) setClock(0)
            var position = base
            for (run in parts) if (run.type == "trun") position = run(run, base, position, limit, duration, size, sampleFlags)
        }

        /** Fragments say when they start. A small gap or overlap goes to the frame before. */
        private fun setClock(time: Long) {
            if (clock < 0) {
                begin = time
            } else if (time != clock) {
                val change = time - clock
                if (change > Int.MAX_VALUE / 2 || durations.lastValue + change < 0) throw Unsupported("the times do not fit")
                durations.changeLast(change.toInt())
            }
            clock = time
        }

        private fun run(
            run: View, base: Long, after: Long, limit: Long, duration: Int, size: Int, sampleFlags: Int,
        ): Long {
            val flags = run.i32(0)
            val count = run.i32(4)
            var at = 8
            var position = after
            if (flags and 0x1 != 0) {
                position = base + run.i32(at)
                at += 4
            }
            val firstFlags = if (flags and 0x4 != 0) run.i32(at).also { at += 4 } else null
            if (count <= 0) return position
            chunks += position
            chunkSizes += count
            for (i in 0 until count) {
                val thisDuration = if (flags and 0x100 != 0) run.i32(at).also { at += 4 } else duration
                val thisSize = if (flags and 0x200 != 0) run.i32(at).also { at += 4 } else size
                val own = if (flags and 0x400 != 0) run.i32(at).also { at += 4 } else sampleFlags
                val thisFlags = if (i == 0 && firstFlags != null) firstFlags else own
                val offset = if (flags and 0x800 != 0) run.i32(at).also { at += 4 } else 0
                if (thisSize < 0 || thisDuration < 0) throw Unsupported("an odd frame")
                sizes += thisSize
                durations.add(thisDuration)
                offsets.add(offset)
                if (thisFlags and NOT_A_KEY == 0) keys += sizes.size
                position += thisSize
                clock += thisDuration
            }
            if (position > limit) throw Unsupported("the file is not complete")
            return position
        }

        private fun track(moov: View, headerEnd: Long, fileEnd: Long): Track {
            val track = moov.need("trak")
            val media = track.need("mdia")
            val info = media.need("minf")
            val description = info.need("stbl").need("stsd")
            val kind = media.need("hdlr").text(8)
            if (kind != "vide" && kind != "soun") throw Unsupported("neither picture nor sound")
            if (description.i32(4) != 1 || description.text(12) in setOf("encv", "enca")) throw Unsupported("protected")
            val shape = track.need("tkhd")
            val header = media.need("mdhd")
            val long = header.u8(0) == 1
            val timescale = header.u32(if (long) 20 else 12)
            if (timescale <= 0 || shape.size < 84) throw Unsupported("odd headers")
            val languageAt = header.from + if (long) 32 else 20

            // The site can ask for a pause before the start, or for the first moments to be left out.
            var delay = begin
            track.child("edts")?.child("elst")?.let { edits ->
                val wide = edits.u8(0) == 1
                var at = 8
                repeat(edits.i32(4)) {
                    val time = if (wide) edits.i64(at) else edits.u32(at)
                    val media = if (wide) edits.i64(at + 8) else edits.i32(at + 4).toLong()
                    at += if (wide) 20 else 12
                    if (media == -1L) delay += time * timescale / moov.need("mvhd").let { it.u32(if (it.u8(0) == 1) 20 else 12) }
                    else if (it == edits.i32(4) - 1) delay -= media
                    else throw Unsupported("a complicated edit list")
                }
            }
            return Track(
                isVideo = kind == "vide", headerEnd = headerEnd, fileEnd = fileEnd,
                shape = shape.data.copyOfRange(shape.to - 60, shape.to),
                language = header.data.copyOfRange(languageAt, languageAt + 4),
                handler = media.need("hdlr"),
                basics = info.children().filter { it.type != "stbl" },
                description = description, timescale = timescale, delay = delay,
                sizes = sizes, durations = durations, offsets = offsets, keys = keys,
                chunks = chunks, chunkSizes = chunkSizes, length = clock - begin,
            )
        }
    }

    // ---- Writing ------------------------------------------------------------------------

    /** Builds boxes in memory. */
    private class Bytes(capacity: Int) {
        var data = ByteArray(capacity)
        var size = 0

        private fun room(more: Int) {
            if (size + more > data.size) data = Arrays.copyOf(data, maxOf(data.size * 3 / 2, size + more))
        }

        fun int(value: Int) {
            room(4)
            put(size, value)
            size += 4
        }

        private fun put(at: Int, value: Int) {
            data[at] = (value ushr 24).toByte()
            data[at + 1] = (value ushr 16).toByte()
            data[at + 2] = (value ushr 8).toByte()
            data[at + 3] = value.toByte()
        }

        fun long(value: Long) {
            int((value ushr 32).toInt())
            int(value.toInt())
        }

        fun raw(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) {
            room(to - from)
            System.arraycopy(bytes, from, data, size, to - from)
            size += to - from
        }

        fun text(value: String) = raw(value.toByteArray(Charsets.ISO_8859_1))

        fun copy(box: View) = box(box.type) { raw(box.data, box.from, box.to) }

        inline fun box(type: String, content: Bytes.() -> Unit) {
            val start = size
            int(0)
            text(type)
            content()
            put(start, size - start)
        }
    }

    private class Index(private val tracks: List<Track>, private val title: String) {
        /** Recordings of live streams can start hours into the clock. Both tracks move to the front together. */
        private val early = tracks.minOf { it.delay * MILLIS / it.timescale }.coerceAtLeast(0)

        /** How long nothing is shown at the start, in milliseconds. */
        private fun pause(track: Track) = maxOf(0, track.delay * MILLIS / track.timescale - early)

        /** Where in the track to begin. */
        private fun entry(track: Track) = track.shift + maxOf(0, -track.delay)

        /** How long the track is shown, in milliseconds, rounded up so that the last frame stays. */
        private fun shown(track: Track): Long {
            val length = track.length + track.offsets.values[0] + track.shift - entry(track)
            return (length.coerceAtLeast(1) * MILLIS + track.timescale - 1) / track.timescale
        }

        fun bytes(): Bytes {
            val out = Bytes(tracks.sumOf { it.sizes.size * 4 + it.offsets.values.size * 8 + it.chunks.size * 8 } + 8192)
            val total = tracks.maxOf { pause(it) + shown(it) }
            out.box("moov") {
                box("mvhd") {
                    if (total > Int.MAX_VALUE) throw Unsupported("too long")
                    repeat(3) { int(0) }
                    int(MILLIS.toInt())
                    int(total.toInt())
                    int(0x00010000) // Normal speed,
                    int(0x01000000) // full volume.
                    repeat(2) { int(0) }
                    for (value in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) int(value)
                    repeat(6) { int(0) }
                    int(tracks.size + 1)
                }
                tracks.forEachIndexed { index, track -> track(track, index + 1) }
                if (title.isNotBlank()) name()
            }
            return out
        }

        private fun Bytes.track(track: Track, id: Int) = box("trak") {
            val time = shown(track)
            val pause = pause(track)
            box("tkhd") {
                int(3) // Switched on and part of the video.
                repeat(2) { int(0) }
                int(id)
                int(0)
                int((pause + time).toInt())
                raw(track.shape)
            }
            if (pause > 0 || entry(track) > 0) {
                box("edts") {
                    box("elst") {
                        int(0)
                        int(if (pause > 0) 2 else 1)
                        if (pause > 0) {
                            int(pause.toInt())
                            int(-1)
                            int(0x10000)
                        }
                        int(time.toInt())
                        if (entry(track) > Int.MAX_VALUE) throw Unsupported("starts too late")
                        int(entry(track).toInt())
                        int(0x10000)
                    }
                }
            }
            box("mdia") {
                box("mdhd") {
                    val long = track.length > Int.MAX_VALUE
                    int(if (long) 0x01000000 else 0)
                    repeat(if (long) 4 else 2) { int(0) }
                    int(track.timescale.toInt())
                    if (long) long(track.length) else int(track.length.toInt())
                    raw(track.language)
                }
                copy(track.handler)
                box("minf") {
                    track.basics.forEach { copy(it) }
                    box("stbl") { tables(track) }
                }
            }
        }

        private fun Bytes.tables(track: Track) {
            copy(track.description)
            box("stts") { runs(track.durations, 0) }
            if (track.offsets.values.size > 1 || track.offsets.values[0] + track.shift != 0) {
                box("ctts") { runs(track.offsets, track.shift) }
            }
            if (track.keys.size < track.sizes.size) {
                if (track.keys.size == 0) throw Unsupported("no key frames")
                box("stss") {
                    int(0)
                    int(track.keys.size)
                    for (i in 0 until track.keys.size) int(track.keys[i])
                }
            }
            box("stsc") {
                val groups = Ints()
                for (i in 0 until track.chunkSizes.size) {
                    if (i == 0 || track.chunkSizes[i] != track.chunkSizes[i - 1]) groups += i
                }
                int(0)
                int(groups.size)
                for (i in 0 until groups.size) {
                    int(groups[i] + 1)
                    int(track.chunkSizes[groups[i]])
                    int(1)
                }
            }
            box("stsz") {
                int(0)
                int(0)
                int(track.sizes.size)
                for (i in 0 until track.sizes.size) int(track.sizes[i])
            }
            val far = track.chunks[track.chunks.size - 1] > 0xFFFFFFFFL
            box(if (far) "co64" else "stco") {
                int(0)
                int(track.chunks.size)
                for (i in 0 until track.chunks.size) if (far) long(track.chunks[i]) else int(track.chunks[i].toInt())
            }
        }

        private fun Bytes.runs(runs: Runs, plus: Int) {
            int(0)
            int(runs.values.size)
            for (i in 0 until runs.values.size) {
                int(runs.counts[i])
                int(runs.values[i] + plus)
            }
        }

        /** The title, where music players look for it. */
        private fun Bytes.name() = box("udta") {
            box("meta") {
                int(0)
                box("hdlr") {
                    repeat(2) { int(0) }
                    text("mdir")
                    text("appl")
                    repeat(2) { int(0) }
                    raw(ByteArray(1))
                }
                box("ilst") {
                    box("\u00A9nam") {
                        box("data") {
                            int(1)
                            int(0)
                            raw(title.toByteArray())
                        }
                    }
                }
            }
        }
    }

    private const val MILLIS = 1000L
    private const val NOT_A_KEY = 0x00010000
    private const val MAX_INDEX = 64L * 1024 * 1024
}
