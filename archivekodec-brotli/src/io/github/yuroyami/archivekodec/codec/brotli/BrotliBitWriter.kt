/*
 * Ported from brotli 1.1.0 (c/enc: write_bits.h).
 *
 * Copyright 2010 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
 * BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.util.writeI32Le
import io.github.yuroyami.archivekodec.util.writeI64Le

/**
 * LSB-first bit writer over [storage] at bit position [pos]: write_bits.h. Each write stores eight
 * bytes as `BrotliWriteBits` does on little-endian targets, so the bytes past the last bit are
 * always zero, which the rewinding and patching of the fast qualities rely on. The array grows
 * on demand.
 */
@ArchiveKodecSpi
public class BrotliBitWriter(capacity: Int) {
    public var storage: ByteArray = ByteArray(capacity + 16)
        private set
    public var pos: Int = 0

    /** Write the low [nBits] (at most 56) of [bits]: `BrotliWriteBits`. */
    public fun writeBits(nBits: Int, bits: Long) {
        val p = pos ushr 3
        if (p + 8 > storage.size) storage = storage.copyOf(maxOf(storage.size * 2, p + 16))
        val s = storage
        writeI64Le(s, p, (s[p].toLong() and 0xFF) or (bits shl (pos and 7)))
        pos += nBits
    }

    /** [writeBits] for an Int value. */
    public fun writeBits(nBits: Int, bits: Int) {
        if (nBits > 24) return writeBits(nBits, bits.toLong() and 0xFFFFFFFFL)
        // The bits end in the four bytes stored, so the byte where the next write starts is clear after them.
        val p = pos ushr 3
        if (p + 8 > storage.size) storage = storage.copyOf(maxOf(storage.size * 2, p + 16))
        writeI32Le(storage, p, (storage[p].toInt() and 0xFF) or (bits shl (pos and 7)))
        pos += nBits
    }

    /** Clear the byte at the byte-aligned [pos]: `BrotliWriteBitsPrepareStorage`. */
    public fun prepareStorage() {
        ensure((pos ushr 3) + 8)
        storage[pos ushr 3] = 0
    }

    /** Round [pos] up to a byte and clear that byte: `JumpToByteBoundary`. */
    public fun jumpToByteBoundary() {
        pos = (pos + 7) and 7.inv()
        ensure((pos ushr 3) + 8)
        storage[pos ushr 3] = 0
    }

    /** Move back to [newPos], clearing the bits from there on in its byte: `RewindBitPosition`. */
    public fun rewind(newPos: Int) {
        val mask = (1 shl (newPos and 7)) - 1
        storage[newPos ushr 3] = (storage[newPos ushr 3].toInt() and mask).toByte()
        pos = newPos
    }

    /** Overwrite [nBits] bits at bit position [at] with [bits]: `UpdateBits`. */
    public fun updateBits(nBits: Int, bits: Int, at: Int) {
        var n = nBits
        var value = bits
        var p = at
        while (n > 0) {
            val bytePos = p ushr 3
            val unchanged = p and 7
            val changed = minOf(n, 8 - unchanged)
            val total = unchanged + changed
            val mask = ((1 shl total) - 1).inv() or ((1 shl unchanged) - 1)
            val keep = storage[bytePos].toInt() and mask
            val put = value and ((1 shl changed) - 1)
            storage[bytePos] = ((put shl unchanged) or keep).toByte()
            n -= changed
            value = value ushr changed
            p += changed
        }
    }

    /** Copy [length] bytes of [src] from [from] to the byte-aligned [pos] and advance past them. */
    public fun copyBytes(src: ByteArray, from: Int, length: Int) {
        val p = pos ushr 3
        ensure(p + length + 8)
        src.copyInto(storage, p, from, from + length)
        pos += length shl 3
    }

    /** The byte at byte offset [index]. */
    public fun byteAt(index: Int): Int = storage[index].toInt() and 0xFF

    /** Grow [storage] to at least [size] bytes. */
    private fun ensure(size: Int) {
        if (size > storage.size) storage = storage.copyOf(maxOf(storage.size * 2, size))
    }
}
