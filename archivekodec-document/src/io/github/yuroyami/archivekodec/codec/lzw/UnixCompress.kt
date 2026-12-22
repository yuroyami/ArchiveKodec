package io.github.yuroyami.archivekodec.codec.lzw

import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * Unix `compress` (`.Z`): magic 1F 9D, a flags byte (maximum code width 9 to 16 and block mode),
 * then LZW codes packed least significant bit first, starting at 9 bits. Codes travel in groups
 * of eight, n bytes for n-bit codes: when the width grows or block mode clears the table (code
 * 256), the rest of the current group is padding. Both directions follow ncompress.
 */
@ArchiveKodecSpi public object UnixCompress {
    private const val CLEAR = 256
    /** Bytes for eight codes of 16 bits, and two more so that a code is read as three bytes. */
    private const val GROUP = 18
    private const val FIRST = 257
    private const val INIT_BITS = 9
    private const val BLOCK_MODE = 0x80
    private const val CHECK_GAP = 10_000
    private const val SLOT_BITS = 17
    private const val MIN_SLOT_BITS = 10

    public fun isCompress(bytes: ByteArray): Boolean = bytes.size >= 3 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x9D.toByte()

    public fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = ByteArrayBuilder(minOf(maxOf(256, input.size * 3), 1 shl 20))
        runSteps { decode(SourceBuffer(ByteSource.of(input)), { b, o, n -> out.append(b, o, n) }, limits) { limits.checkRatio(input.size.toLong(), it) } }
        return out.takeByteArray()
    }

    /**
     * Decode the stream read from [source] to [sink] and return the byte count. Memory is the
     * code table, at most 64 Ki entries, whatever the input's size.
     */
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        return runSteps { decode(input, sink, limits) { limits.checkStreamRatio(input.streamPosition, it) } }
    }

    /** The output of [decompress] as a source, decoded in pieces of about 64 KiB. */
    internal fun source(source: ByteSource, limits: ArchiveLimits): ByteSource {
        val input = SourceBuffer(source)
        return SteppedSource(source) { decode(input, it, limits) { limits.checkStreamRatio(input.streamPosition, it) } }
    }

    /** The decoder; [checkRatio] checks the output so far against the compressed size, whole or read so far. */
    private suspend fun Steps.decode(input: SourceBuffer, sink: ByteSink, limits: ArchiveLimits, checkRatio: (Long) -> Unit): Long {
        limits.checkOutputSize(0)
        val header = ByteArray(3)
        if (!input.ensure(3)) throw ArchiveFormatException("compress: missing 1F 9D magic", 0)
        input.readFully(header, 0, 3, "compress header")
        if (!isCompress(header)) throw ArchiveFormatException("compress: missing 1F 9D magic", 0)
        val flags = header[2].toInt() and 0xFF
        val maxBits = flags and 0x1F
        if (maxBits !in INIT_BITS..16) throw ArchiveFormatException("compress: maximum code width $maxBits is not 9 to 16", 2)
        // ncompress changes width differently when the first width is already the widest, in a way
        // not pinned down here; refusing beats returning wrong bytes. `compress -b9` is rare.
        if (maxBits == INIT_BITS) throw ArchiveUnsupportedException("compress: a maximum code width of 9 is not supported", 2)
        if (flags and 0x60 != 0) throw ArchiveFormatException("compress: reserved flag bits are set", 2)
        val block = flags and BLOCK_MODE != 0
        val maxMaxCode = 1 shl maxBits
        val prefix = IntArray(maxMaxCode)
        val suffix = ByteArray(maxMaxCode)
        for (i in 0 until 256) suffix[i] = i.toByte()
        val stack = ByteArray(maxMaxCode)
        val pending = ByteArray(64 * 1024)
        var pendingSize = 0
        var wrote = false
        var total = 0L

        var bits = INIT_BITS
        // At the widest code the table fills completely before anything changes.
        fun limitFor(width: Int) = if (width == maxBits) maxMaxCode else (1 shl width) - 1
        var maxCode = limitFor(bits)
        var freeEnt = if (block) FIRST else 256
        var clearFlag = false
        // The current group of `bits` bytes: its stream offset, how many bits it holds, and the bit offset into it.
        val group = ByteArray(GROUP)
        var groupStart = 3L
        var groupBits = 0
        var offset = 0

        fun getCode(): Int {
            if (clearFlag || offset + bits > groupBits || freeEnt > maxCode) {
                if (freeEnt > maxCode) {
                    bits++
                    maxCode = limitFor(bits)
                }
                if (clearFlag) {
                    bits = INIT_BITS
                    maxCode = limitFor(bits)
                    clearFlag = false
                }
                // A new group of `bits` bytes; whatever was left of the old one is padding.
                groupStart = input.streamPosition
                var length = 0
                while (length < bits && input.ensure(1)) {
                    val n = minOf(bits - length, input.available)
                    input.buffer.copyInto(group, length, input.position, input.position + n)
                    input.position += n
                    length += n
                }
                if (length <= 0) return -1
                groupBits = length * 8
                offset = 0
                if (offset + bits > groupBits) return -1
            }
            val at = offset ushr 3
            val word = (group[at].toInt() and 0xFF) or ((group[at + 1].toInt() and 0xFF) shl 8) or ((group[at + 2].toInt() and 0xFF) shl 16)
            val code = (word ushr (offset and 7)) and ((1 shl bits) - 1)
            offset += bits
            return code
        }

        fun flush() {
            if (pendingSize > 0) { sink.write(pending, 0, pendingSize); pendingSize = 0; wrote = true }
        }

        fun emit(bytes: ByteArray, from: Int, to: Int) {
            val length = to - from
            limits.checkOutputSize(total + length)
            checkRatio(total + length)
            if (pendingSize + length > pending.size) flush()
            if (length > pending.size) sink.write(bytes, from, length)
            else { bytes.copyInto(pending, pendingSize, from, to); pendingSize += length }
            total += length
        }

        var oldCode = getCode()
        if (oldCode == -1) return 0
        if (oldCode > 255) throw ArchiveFormatException("compress: the first code $oldCode is not a literal", 3)
        var finChar = oldCode
        emit(byteArrayOf(finChar.toByte()), 0, 1)
        while (true) {
            var code = getCode()
            if (code == -1) break
            if (code == CLEAR && block) {
                clearFlag = true
                freeEnt = FIRST - 1
                code = getCode()
                if (code == -1) break
            }
            val inCode = code
            var top = stack.size
            if (code >= freeEnt) {
                if (code > freeEnt) throw ArchiveFormatException("compress: code $code is past the table's next entry $freeEnt", groupStart)
                stack[--top] = finChar.toByte()
                code = oldCode
            }
            while (code >= 256) {
                if (top == 0) throw ArchiveFormatException("compress: a code's string is longer than the table", groupStart)
                stack[--top] = suffix[code]
                code = prefix[code]
            }
            finChar = suffix[code].toInt() and 0xFF
            stack[--top] = finChar.toByte()
            emit(stack, top, stack.size)
            if (freeEnt < maxMaxCode) {
                prefix[freeEnt] = oldCode
                suffix[freeEnt] = finChar.toByte()
                freeEnt++
            }
            oldCode = inCode
            if (wrote) {
                wrote = false
                yield(Unit)
            }
        }
        flush()
        return total
    }

    public fun compress(data: ByteArray, maxBits: Int = 16): ByteArray {
        val encoder = Encoder(maxBits, ByteArrayBuilder(maxOf(64, data.size / 2)))
        encoder.feed(data, 0, data.size)
        encoder.finish()
        return encoder.out.takeByteArray()
    }

    /**
     * The encoder's state between pieces of input, so a session's output equals [compress]'s
     * however the input is split. Output accumulates in [out] a code group at a time.
     */
    public class Encoder(private val maxBits: Int, public val out: ByteArrayBuilder) {
        private val maxMaxCode = 1 shl maxBits
        // (prefix code shl 8 or next byte) to code, one table for every width: open addressing
        // over primitive arrays, so nothing is boxed. It starts at 1 Ki slots and doubles while
        // half full, up to 128 Ki slots for the 64 Ki codes, so a short input stays cheap.
        private var slotBits = MIN_SLOT_BITS
        private var keys = IntArray(1 shl slotBits).also { it.fill(-1) }
        private var values = IntArray(1 shl slotBits)
        private var used = 0

        private fun slotOf(key: Int): Int {
            val mask = (1 shl slotBits) - 1
            var slot = (key * -0x61c88647) ushr (32 - slotBits)
            while (true) {
                val k = keys[slot]
                if (k == -1 || k == key) return slot
                slot = (slot + 1) and mask
            }
        }

        /** Store [key] at [slot] (from [slotOf]), growing the table once it is half full. */
        private fun put(slot: Int, key: Int, value: Int) {
            keys[slot] = key
            values[slot] = value
            if (++used * 2 <= keys.size || slotBits == SLOT_BITS) return
            val oldKeys = keys
            val oldValues = values
            slotBits++
            keys = IntArray(1 shl slotBits).also { it.fill(-1) }
            values = IntArray(1 shl slotBits)
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k == -1) continue
                val at = slotOf(k)
                keys[at] = k
                values[at] = oldValues[i]
            }
        }
        private var bits = INIT_BITS
        private var maxCode = limitFor(bits)
        private var freeEnt = FIRST
        private var clearFlag = false
        private val group = ByteArray(GROUP)
        private var offset = 0
        private var bytesOut = 3L
        private var checkpoint = CHECK_GAP.toLong()
        private var ratio = 0L
        private var ent = -1
        private var inCount = 0L

        init {
            require(maxBits in INIT_BITS + 1..16) { "compress: maximum code width must be 10 to 16, not $maxBits" }
            out.append(0x1F); out.append(0x9D.toByte()); out.append((BLOCK_MODE or maxBits).toByte())
        }

        private fun limitFor(width: Int) = if (width == maxBits) maxMaxCode else (1 shl width) - 1

        private fun writeGroup(count: Int) {
            out.append(group, 0, count)
            bytesOut += count
            group.fill(0)
            offset = 0
        }

        private fun output(code: Int) {
            val at = offset ushr 3
            val word = code shl (offset and 7)
            group[at] = (group[at].toInt() or word).toByte()
            group[at + 1] = (group[at + 1].toInt() or (word ushr 8)).toByte()
            group[at + 2] = (group[at + 2].toInt() or (word ushr 16)).toByte()
            offset += bits
            if (offset == bits * 8) writeGroup(bits)
            if (freeEnt > maxCode || clearFlag) {
                // The whole group goes out, padding and all, before the width changes.
                if (offset > 0) writeGroup(bits)
                if (clearFlag) {
                    bits = INIT_BITS
                    maxCode = limitFor(bits)
                    clearFlag = false
                } else {
                    bits++
                    maxCode = limitFor(bits)
                }
            }
        }

        public fun feed(data: ByteArray, from: Int, length: Int) {
            var index = from
            val end = from + length
            if (ent < 0 && index < end) {
                ent = data[index++].toInt() and 0xFF
                inCount = 1
            }
            while (index < end) {
                val c = data[index++].toInt() and 0xFF
                inCount++
                val key = (ent shl 8) or c
                val slot = slotOf(key)
                if (keys[slot] == key) {
                    ent = values[slot]
                    continue
                }
                output(ent)
                ent = c
                if (freeEnt < maxMaxCode) {
                    put(slot, key, freeEnt++)
                } else if (inCount >= checkpoint) {
                    // ncompress's cl_block: clear the table once the ratio stops improving.
                    checkpoint = inCount + CHECK_GAP
                    val current = if (inCount > 0x007FFFFF) { val r = bytesOut ushr 8; if (r == 0L) Long.MAX_VALUE else inCount / r } else (inCount shl 8) / bytesOut
                    if (current > ratio) {
                        ratio = current
                    } else {
                        ratio = 0
                        keys.fill(-1)
                        used = 0
                        freeEnt = FIRST
                        clearFlag = true
                        output(CLEAR)
                    }
                }
            }
        }

        /** Write the last code and the partial group. */
        public fun finish() {
            if (ent < 0) return
            output(ent)
            if (offset > 0) writeGroup((offset + 7) / 8)
        }
    }

    /** Streaming [compress]: the same bytes, written to [sink] about every 64 KiB. */
    public class Session(private val sink: io.github.yuroyami.archivekodec.codec.ByteSink) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val encoder = Encoder(16, ByteArrayBuilder(DRAIN + 64))
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, DRAIN)
                encoder.feed(bytes, at, n)
                at += n
                if (encoder.out.size >= DRAIN) drain()
            }
        }

        /** Writes the code groups completed so far; compress has no way to end a group early. */
        override fun flush() {
            check(!finished) { "the session is finished" }
            drain()
        }

        override fun finish() {
            if (finished) return
            finished = true
            encoder.finish()
            drain()
        }

        private fun drain() {
            if (encoder.out.size == 0) return
            val bytes = encoder.out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        private companion object {
            const val DRAIN = 64 * 1024
        }
    }
}
