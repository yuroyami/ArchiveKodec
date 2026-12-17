package io.github.yuroyami.archivekodec.codec.xpress

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.LzOutput

/**
 * Decoder of a whole XPRESS Huffman stream as [MS-XCA] 2.2.4 decodes it, the codec form: a block
 * per 65536 bytes of output, each with its own code table, the bit reader restarted after each
 * block's table and matches reaching back up to 65535 bytes, across blocks. The stream's size is
 * not stored, so it ends at the end-of-data symbol 256 read with the input exhausted, or where too
 * few bytes remain for another block's table.
 */
internal class XpressStream private constructor(private val input: SourceBuffer, private val out: LzOutput) {
    private val lengths = IntArray(SYMBOLS)
    private val table = IntArray(1 shl MAX_CODE)
    private var nextBits = 0
    private var extra = 0

    private fun fail(message: String): Nothing = throw ArchiveFormatException("XPRESS: $message", input.streamPosition)

    private fun read16(): Int {
        val low = input.read()
        val high = input.read()
        if (high < 0) fail("compressed data ends early")
        return low or (high shl 8)
    }

    private fun buildTable(raw: ByteArray) {
        for (i in 0 until SYMBOLS / 2) {
            val b = raw[i].toInt() and 0xFF
            lengths[2 * i] = b and 0x0F
            lengths[2 * i + 1] = b ushr 4
        }
        var entry = 0
        for (length in 1..MAX_CODE) {
            val span = 1 shl (MAX_CODE - length)
            for (symbol in 0 until SYMBOLS) {
                if (lengths[symbol] != length) continue
                if (entry + span > table.size) fail("code table is oversubscribed")
                table.fill((symbol shl 4) or length, entry, entry + span)
                entry += span
            }
        }
        if (entry != table.size) fail("code table is incomplete")
    }

    private fun consume(count: Int) {
        nextBits = nextBits shl count
        extra -= count
        if (extra < 0) {
            nextBits = nextBits or (read16() shl -extra)
            extra += 16
        }
    }

    private fun run() {
        val raw = ByteArray(SYMBOLS / 2)
        while (true) {
            if (!input.ensure(SYMBOLS / 2)) {
                // Too little left for a table: the stream ended at a block boundary.
                while (input.read() >= 0) Unit
                return
            }
            input.readFully(raw, 0, raw.size, "XPRESS code table")
            buildTable(raw)
            nextBits = (read16() shl 16) or read16()
            extra = 16
            val blockEnd = out.produced + BLOCK
            while (out.produced < blockEnd) {
                val entry = table[nextBits ushr (32 - MAX_CODE)]
                val symbol = entry ushr 4
                consume(entry and 15)
                if (symbol < 256) {
                    out.put(symbol)
                    continue
                }
                if (symbol == END_OF_DATA && input.atEnd()) return
                val header = symbol - 256
                var length = header and 15
                val offsetBits = header ushr 4
                if (length == 15) {
                    length = input.read()
                    if (length < 0) fail("match length byte is missing")
                    if (length == 255) {
                        length = read16()
                        if (length < 15) fail("match length $length is too short for its form")
                        length -= 15
                    }
                    length += 15
                }
                length += MIN_MATCH
                val offset = if (offsetBits == 0) 1 else (nextBits ushr (32 - offsetBits)) + (1 shl offsetBits)
                if (offsetBits != 0) consume(offsetBits)
                if (offset > out.produced) fail("match offset $offset reaches before the stream")
                out.copy(offset - 1, length)
            }
        }
    }

    companion object {
        private const val SYMBOLS = 512
        private const val MAX_CODE = 15
        private const val BLOCK = 65536
        private const val MIN_MATCH = 3
        private const val END_OF_DATA = 256

        /** The history a decoder keeps: the farthest a match reaches. */
        const val WINDOW = 65536

        fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
            val out = LzOutput(limits, data.size)
            XpressStream(SourceBuffer(ByteSource.of(data)), out).run()
            return out.take()
        }

        fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
            val input = SourceBuffer(source)
            val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = WINDOW)
            out.compressedProgress = { input.streamPosition }
            XpressStream(input, out).run()
            out.flush()
            return out.produced
        }
    }
}
