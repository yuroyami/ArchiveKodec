package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * A 7z filter coder run over a stream as it is written, rather than over the whole output: what
 * the coder before it produces goes in through [write], the filtered bytes come out of [out], and
 * [finish] writes what the filter still holds. Memory is one piece.
 */
@InternalArchiveKodecApi public abstract class FilterSink(protected val out: ByteSink) : ByteSink {
    public abstract fun finish()

    public companion object {
        private val METHODS = setOf("03", "03030103", "03030205", "05", "03030401", "06", "03030501", "07", "03030701", "08", "03030805", "09", "0a")

        /** True when 7z method [method] is a filter that [of] streams. */
        public fun streams(method: String): Boolean = method in METHODS

        /**
         * The streaming form of 7z filter [method] with [properties], writing to [out], or null
         * when the method is not a filter this file streams.
         */
        public fun of(method: String, properties: ByteArray, out: ByteSink): FilterSink? = when (method) {
            "03" -> DeltaSink(out, (properties.firstOrNull()?.toInt()?.and(0xFF) ?: 0) + 1)
            "03030103" -> X86Sink(out, branchStart(properties))
            "03030205", "05" -> BranchSink(out, branchStart(properties), Bcj::powerPcDecode)
            "03030401", "06" -> BranchSink(out, branchStart(properties), Bcj::ia64Decode)
            "03030501", "07" -> BranchSink(out, branchStart(properties), Bcj::armDecode)
            "03030701", "08" -> BranchSink(out, branchStart(properties), Bcj::armThumbDecode)
            "03030805", "09" -> BranchSink(out, branchStart(properties), Bcj::sparcDecode)
            "0a" -> BranchSink(out, branchStart(properties), Bcj::arm64Decode)
            "0b" -> BranchSink(out, branchStart(properties), Bcj::riscVDecode)
            else -> null
        }

        /**
         * The encoding form of 7z filter [method] with [properties], the inverse of [of]: what
         * goes in through [write] is the coder's input, and the filtered bytes, which [of]
         * turns back into it, come out of [out]. Null when the method is not such a filter.
         */
        public fun encoderOf(method: String, properties: ByteArray, out: ByteSink): FilterSink? = when (method) {
            "03" -> DeltaEncodeSink(out, (properties.firstOrNull()?.toInt()?.and(0xFF) ?: 0) + 1)
            "03030103" -> X86Sink(out, branchStart(properties), encoding = true)
            "03030205", "05" -> BranchSink(out, branchStart(properties), Bcj::powerPcEncode)
            "03030401", "06" -> BranchSink(out, branchStart(properties), Bcj::ia64Encode)
            "03030501", "07" -> BranchSink(out, branchStart(properties), Bcj::armEncode)
            "03030701", "08" -> BranchSink(out, branchStart(properties), Bcj::armThumbEncode)
            "03030805", "09" -> BranchSink(out, branchStart(properties), Bcj::sparcEncode)
            "0a" -> BranchSink(out, branchStart(properties), Bcj::arm64Encode)
            "0b" -> BranchSink(out, branchStart(properties), Bcj::riscVEncode)
            else -> null
        }

        /** A branch filter's optional start offset: four little-endian bytes of properties. */
        private fun branchStart(properties: ByteArray): Int = when (properties.size) {
            0 -> 0
            4 -> readI32Le(properties, 0).also {
                if (it < 0) throw ArchiveUnsupportedException("7z: a branch filter start offset above 2 GiB is not supported")
            }
            else -> throw ArchiveFormatException("7z: branch filter properties must be empty or four bytes")
        }

        public const val PIECE: Int = 1 shl 16
    }
}

/** Delta: each byte is added to the one [distance] bytes before it in the output. */
internal class DeltaSink(out: ByteSink, private val distance: Int) : FilterSink(out) {
    private val history = ByteArray(256)
    private var index = 0
    private val piece = ByteArray(PIECE)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        var left = length
        while (left > 0) {
            val n = minOf(left, piece.size)
            for (k in 0 until n) {
                val value = (bytes[at + k] + history[(index - distance) and 0xFF]).toByte()
                history[index and 0xFF] = value
                piece[k] = value
                index++
            }
            out.write(piece, 0, n)
            at += n
            left -= n
        }
    }

    override fun finish() {}
}

/** Delta encoding: each byte is stored as its difference from the input byte [distance] before it. */
internal class DeltaEncodeSink(out: ByteSink, private val distance: Int) : FilterSink(out) {
    private val history = ByteArray(256)
    private var index = 0
    private val piece = ByteArray(PIECE)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        var left = length
        while (left > 0) {
            val n = minOf(left, piece.size)
            for (k in 0 until n) {
                val value = bytes[at + k]
                piece[k] = (value - history[(index - distance) and 0xFF]).toByte()
                history[index and 0xFF] = value
                index++
            }
            out.write(piece, 0, n)
            at += n
            left -= n
        }
    }

    override fun finish() {}
}

/**
 * A branch filter whose whole-array [convert] returns the first position it did not examine:
 * pieces are converted with their stream position as the start, and the unexamined tail waits
 * for the next piece, so each instruction is converted once, as over the whole stream.
 */
internal class BranchSink(out: ByteSink, private val start: Int, private val convert: (ByteArray, Int) -> Int) : FilterSink(out) {
    private var buffer = ByteArray(PIECE + 32)
    private var filled = 0
    private var position = 0

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        var left = length
        while (left > 0) {
            val n = minOf(left, buffer.size - filled)
            bytes.copyInto(buffer, filled, at, at + n)
            filled += n
            at += n
            left -= n
            if (filled == buffer.size) convertPiece()
        }
    }

    private fun convertPiece() {
        val piece = buffer.copyOf(filled)
        val done = convert(piece, start + position)
        out.write(piece, 0, done)
        piece.copyInto(buffer, 0, done, filled)
        filled -= done
        position += done
    }

    override fun finish() {
        val piece = buffer.copyOf(filled)
        convert(piece, start + position)
        out.write(piece, 0, filled)
        position += filled
        filled = 0
    }
}

/**
 * The x86 filter over a stream: the LZMA SDK's `x86_Convert` with its state carried between
 * pieces, decoding or, with [encoding], encoding. Each call converts up to its last four bytes, which wait for the next piece; the
 * stream's last four bytes are never converted, as in [Bcj.x86Decode].
 */
internal class X86Sink(out: ByteSink, private val start: Int, private val encoding: Boolean = false) : FilterSink(out) {
    private val buffer = ByteArray(PIECE + 8)
    private var filled = 0
    private var position = 0
    private var state = 0

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        var left = length
        while (left > 0) {
            val n = minOf(left, buffer.size - filled)
            bytes.copyInto(buffer, filled, at, at + n)
            filled += n
            at += n
            left -= n
            if (filled == buffer.size) {
                val done = convert(buffer, filled, start + position)
                out.write(buffer, 0, done)
                buffer.copyInto(buffer, 0, done, filled)
                filled -= done
                position += done
            }
        }
    }

    override fun finish() {
        convert(buffer, filled, start + position)
        out.write(buffer, 0, filled)
        position += filled
        filled = 0
    }

    private fun msByte(b: Int): Boolean = ((b + 1) and 0xFE) == 0

    /** Convert `data[0, size)`, whose first byte is at stream position [ip], and return how far it got. */
    private fun convert(data: ByteArray, size: Int, ip: Int): Int {
        if (size < 5) return 0
        var mask = state and 7
        val limit = size - 4
        var pos = 0
        val base = ip + 5
        while (true) {
            var p = pos
            while (p < limit && (data[p].toInt() and 0xFE) != 0xE8) p++
            val d = p - pos
            pos = p
            if (p >= limit) {
                state = if (d > 2) 0 else mask ushr d
                return pos
            }
            if (d > 2) {
                mask = 0
            } else {
                mask = mask ushr d
                if (mask != 0 && (mask > 4 || mask == 3 || msByte(data[p + (mask ushr 1) + 1].toInt() and 0xFF))) {
                    mask = (mask ushr 1) or 4
                    pos++
                    continue
                }
            }
            if (msByte(data[p + 4].toInt() and 0xFF)) {
                var v = ((data[p + 4].toInt() and 0xFF) shl 24) or ((data[p + 3].toInt() and 0xFF) shl 16) or
                    ((data[p + 2].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                val cur = base + pos
                pos += 5
                if (encoding) v += cur else v -= cur
                if (mask != 0) {
                    val sh = (mask and 6) shl 2
                    if (msByte((v ushr sh) and 0xFF)) {
                        v = v xor ((0x100 shl sh) - 1)
                        if (encoding) v += cur else v -= cur
                    }
                    mask = 0
                }
                data[p + 1] = v.toByte()
                data[p + 2] = (v ushr 8).toByte()
                data[p + 3] = (v ushr 16).toByte()
                data[p + 4] = (0 - ((v ushr 24) and 1)).toByte()
            } else {
                mask = (mask ushr 1) or 4
                pos++
            }
        }
    }
}
