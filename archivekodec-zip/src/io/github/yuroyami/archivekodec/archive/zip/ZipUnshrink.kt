package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * ZIP method 1, Shrink: LZW with codes of 9 to 13 bits, least significant bit first, after PKWARE
 * APPNOTE 6.3.10 section 5.1. The code size grows only when the stream says so (256 then 1), and
 * 256 then 2 clears every leaf of the code tree, whose codes are reused lowest first. The stream
 * ends with its data; there is no end code.
 *
 * Where the note is silent this follows Info-ZIP UnZip 6.0's `unshrink.c` (Info-ZIP license):
 * a code is a node with a parent and a byte, its string read back from the leaf; the code being
 * defined right now (the lowest free one) may be used, and then stands for the previous string
 * followed by its first byte, also where it is the parent of the code read; the new code is the
 * previous code followed by the first byte of the current string, even when a partial clear has
 * just freed that previous code. The note's clear of all leaves is taken over the whole table,
 * as 7-Zip's decoder does too, where `unshrink.c` stops at the last code it assigned; the two
 * agree on streams that clear only a full table, as PKZIP does; on a stream that clears
 * earlier, UnZip can fail where 7-Zip and this decoder agree.
 *
 * Stricter than `unshrink.c`: a first code that is not a byte, a control code other than 1 or 2,
 * a free code other than the one being defined, a code size past 13 and a string that loops all
 * fail with an [io.github.yuroyami.archivekodec.base.ArchiveFormatException] instead of output.
 * A code defined when no code is free is dropped, as PKZIP's compressor drops it.
 */
internal object ZipUnshrink {
    private const val CODES = 8192
    private const val CONTROL = 256
    private const val FIRST_FREE = 257
    private const val FREE = -1
    private const val MAX_BITS = 13

    fun decode(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        // parent (4 B), byte, string stack and the clear's marks per code, and the output ring.
        ZipLegacy.checkMemory(limits, CODES * 7L + LegacyOutput.WINDOW, "shrink")
        val bits = LegacyBits(source, "shrink")
        val out = LegacyOutput(sink, limits)
        val parent = IntArray(CODES)
        val suffix = ByteArray(CODES)
        val stack = ByteArray(CODES)
        val marked = BooleanArray(CODES)
        for (code in 0 until CONTROL) {
            parent[code] = FREE
            suffix[code] = code.toByte()
        }
        for (code in CONTROL until CODES) parent[code] = FREE
        var codeSize = 9
        var previous = -1
        var previousFirst = 0
        var next = FIRST_FREE

        while (bits.has(codeSize)) {
            val code = bits.read(codeSize)
            if (code == CONTROL) {
                when (bits.read(codeSize)) {
                    1 -> {
                        if (++codeSize > MAX_BITS) throw bits.fail("the code size passes $MAX_BITS bits")
                    }
                    2 -> {
                        // Clear every leaf: each code in use that no code in use names as its parent.
                        for (c in FIRST_FREE until CODES) {
                            val p = parent[c]
                            if (p >= FIRST_FREE) marked[p] = true
                        }
                        for (c in FIRST_FREE until CODES) {
                            if (marked[c]) marked[c] = false else parent[c] = FREE
                        }
                        next = FIRST_FREE
                        while (next < CODES && parent[next] != FREE) next++
                    }
                    else -> throw bits.fail("unknown control code")
                }
                continue
            }
            if (previous < 0) {
                if (code > 0xFF) throw bits.fail("the first code is not a byte")
                out.put(code)
                previous = code
                previousFirst = code
                continue
            }
            // Read the string back from its last byte onto the stack.
            var top = CODES
            var c = code
            while (c > 0xFF) {
                if (top == 0) throw bits.fail("a code's string loops")
                if (parent[c] == FREE) {
                    // Only the code being defined may be used while free: the previous string
                    // and its first byte.
                    if (c != next) throw bits.fail("code $c is not defined")
                    stack[--top] = previousFirst.toByte()
                    c = previous
                } else {
                    stack[--top] = suffix[c]
                    c = parent[c]
                }
            }
            if (top == 0) throw bits.fail("a code's string loops")
            stack[--top] = c.toByte()
            for (i in top until CODES) out.put(stack[i].toInt())
            val first = stack[top].toInt() and 0xFF
            if (next < CODES) {
                parent[next] = previous
                suffix[next] = first.toByte()
                do next++ while (next < CODES && parent[next] != FREE)
            }
            previous = code
            previousFirst = first
        }
        return out.finish()
    }
}
