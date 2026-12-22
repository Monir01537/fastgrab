package app.fastgrab.engine

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Tracks how much of each piece of a file has arrived.
 * It is saved next to the partial file, so a download survives a restart of the phone.
 */
class PieceMap private constructor(
    val total: Long,
    val pieceSize: Long,
    private val done: AtomicLongArray,
) {
    constructor(total: Long, pieceSize: Long) :
        this(total, pieceSize, AtomicLongArray(countFor(total, pieceSize)))

    val count: Int get() = done.length()

    fun start(piece: Int): Long = piece * pieceSize
    fun length(piece: Int): Long = minOf(pieceSize, total - start(piece))
    fun done(piece: Int): Long = done.get(piece)
    fun isComplete(piece: Int): Boolean = done(piece) >= length(piece)

    /** Each piece belongs to one worker at a time, so a plain add is safe. */
    fun add(piece: Int, bytes: Int) {
        done.addAndGet(piece, bytes.toLong())
    }

    fun downloaded(): Long {
        var sum = 0L
        for (i in 0 until count) sum += done.get(i)
        return sum
    }

    /** Fill level of at most [max] equal cells, for the progress bar. */
    fun cells(max: Int): FloatArray {
        val size = minOf(max, count)
        val filled = LongArray(size)
        val capacity = LongArray(size)
        for (piece in 0 until count) {
            val cell = (piece.toLong() * size / count).toInt()
            filled[cell] += done(piece)
            capacity[cell] += length(piece)
        }
        return FloatArray(size) { if (capacity[it] == 0L) 0f else filled[it].toFloat() / capacity[it] }
    }

    fun save(file: File, validator: String?) {
        val temp = File(file.path + ".new")
        DataOutputStream(temp.outputStream().buffered()).use { out ->
            out.writeInt(MAGIC)
            out.writeLong(total)
            out.writeLong(pieceSize)
            out.writeUTF(validator ?: "")
            out.writeInt(count)
            for (i in 0 until count) out.writeLong(done.get(i))
        }
        // A rename is all or nothing, so a crash never leaves half a map behind.
        if (!temp.renameTo(file)) throw IOException("Could not save download progress")
    }

    companion object {
        private const val MAGIC = 0x46475031 // "FGP1"
        private const val MIB = 1024L * 1024L
        private const val MIN_PIECE = 2 * MIB
        private const val MAX_PIECE = 16 * MIB

        private fun countFor(total: Long, pieceSize: Long): Int =
            ((total + pieceSize - 1) / pieceSize).toInt()

        /** Small enough that no connection is left dragging at the end, large enough to be efficient. */
        fun pieceSizeFor(total: Long, connections: Int): Long =
            (total / (connections * 4L)).coerceIn(MIN_PIECE, MAX_PIECE)

        /** Returns null when there is nothing usable, or it belongs to another version of the file. */
        fun load(file: File, total: Long, validator: String?): PieceMap? {
            if (!file.isFile) return null
            return try {
                DataInputStream(file.inputStream().buffered()).use { input ->
                    if (input.readInt() != MAGIC) return null
                    if (input.readLong() != total) return null
                    val pieceSize = input.readLong()
                    if (pieceSize <= 0) return null
                    if (input.readUTF() != (validator ?: "")) return null
                    val count = input.readInt()
                    if (count != countFor(total, pieceSize)) return null
                    val map = PieceMap(total, pieceSize)
                    for (i in 0 until count) {
                        val value = input.readLong()
                        if (value < 0 || value > map.length(i)) return null
                        map.done.set(i, value)
                    }
                    map
                }
            } catch (e: IOException) {
                null
            }
        }
    }
}
