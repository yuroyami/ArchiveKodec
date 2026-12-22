/*
 * Ported from Apple's LZFSE reference implementation (https://github.com/lzfse/lzfse,
 * lzvn_decode_base.c). Copyright (c) 2015-2016, Apple Inc. All rights reserved.
 * BSD 3-Clause license; the full notice is in LzfseDecoder.kt and the NOTICE file.
 */
package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.util.LzOutput

/**
 * LZVN, the byte-oriented LZ coder inside LZFSE's `bvxn` blocks and Apple's compressed files.
 * Each opcode carries a literal length L, a match length M and a distance D, or reuses the
 * previous distance; opcode 6 followed by seven bytes ends the stream.
 */
internal object Lzvn {
    private const val SML_D = 0
    private const val MED_D = 1
    private const val LRG_D = 2
    private const val PRE_D = 3
    private const val SML_M = 4
    private const val LRG_M = 5
    private const val SML_L = 6
    private const val LRG_L = 7
    private const val NOP = 8
    private const val EOS = 9
    private const val UDEF = 10

    private val KIND = ByteArray(256) { kindOf(it).toByte() }

    private fun kindOf(opc: Int): Int = when {
        opc == 0xE0 -> LRG_L
        opc in 0xE1..0xEF -> SML_L
        opc == 0xF0 -> LRG_M
        opc in 0xF1..0xFF -> SML_M
        opc in 0xA0..0xBF -> MED_D
        opc in 0x70..0x7F || opc in 0xD0..0xDF -> UDEF
        opc and 7 == 7 -> LRG_D
        opc and 7 == 6 -> when (opc) {
            6 -> EOS
            14, 22 -> NOP
            in 30..62 -> UDEF
            else -> PRE_D
        }
        else -> SML_D
    }

    private fun fail(message: String, offset: Long): Nothing = throw ArchiveFormatException("lzvn: $message", offset)

    /** The farthest a match reaches back. */
    const val MAX_DISTANCE = 0xFFFF

    /** The bytes the longest opcode and its literals take, and more than the end marker's 8. */
    const val LONGEST = 3 + 271

    /**
     * Decode `input[from, end)` into [out] up to its end-of-stream opcode, producing at most
     * [limit] bytes (no bound when negative). Returns the index after the end marker.
     * [offset] is the stream position of `input[from]`, for errors.
     */
    fun decode(input: ByteArray, from: Int, end: Int, out: LzOutput, limit: Long, offset: Long): Int =
        Run(out, limit).decode(input, from, end, offset, last = true)

    /** Decode the stream read from [input] into [out], up to and with its end marker. */
    fun decode(input: SourceBuffer, out: LzOutput) {
        val run = Run(out, -1)
        while (!run.ended) {
            val last = !input.ensure(LONGEST)
            input.position = run.decode(input.buffer, input.position, input.end, input.streamPosition, last)
        }
    }

    /** One stream, decoded in one or more parts: the previous distance carries over. */
    private class Run(private val out: LzOutput, private val limit: Long) {
        private var d = 0
        private val start = out.produced
        var ended = false
            private set

        /** Decode up to the end marker or, unless this is the [last] part, to where an opcode may be cut. */
        fun decode(input: ByteArray, from: Int, end: Int, offset: Long, last: Boolean): Int {
            var p = from
            while (true) {
                if (!last && end - p < LONGEST) return p
                if (p >= end) fail("stream ends without an end-of-stream opcode", offset + (p - from))
                val opc = input[p].toInt() and 0xFF
                var l = 0
                var m = 0
                var len: Int
                when (KIND[opc].toInt()) {
                    SML_D -> {
                        len = 2
                        l = opc ushr 6
                        m = ((opc ushr 3) and 7) + 3
                        if (p + 1 >= end) fail("opcode is truncated", offset + (p - from))
                        d = ((opc and 7) shl 8) or (input[p + 1].toInt() and 0xFF)
                    }
                    MED_D -> {
                        len = 3
                        l = (opc ushr 3) and 3
                        if (p + 2 >= end) fail("opcode is truncated", offset + (p - from))
                        val w = (input[p + 1].toInt() and 0xFF) or ((input[p + 2].toInt() and 0xFF) shl 8)
                        m = (((opc and 7) shl 2) or (w and 3)) + 3
                        d = w ushr 2
                    }
                    LRG_D -> {
                        len = 3
                        l = opc ushr 6
                        m = ((opc ushr 3) and 7) + 3
                        if (p + 2 >= end) fail("opcode is truncated", offset + (p - from))
                        d = (input[p + 1].toInt() and 0xFF) or ((input[p + 2].toInt() and 0xFF) shl 8)
                    }
                    PRE_D -> {
                        len = 1
                        l = opc ushr 6
                        m = ((opc ushr 3) and 7) + 3
                    }
                    SML_M -> {
                        len = 1
                        m = opc and 0xF
                    }
                    LRG_M -> {
                        len = 2
                        if (p + 1 >= end) fail("opcode is truncated", offset + (p - from))
                        m = (input[p + 1].toInt() and 0xFF) + 16
                    }
                    SML_L -> {
                        len = 1
                        l = opc and 0xF
                    }
                    LRG_L -> {
                        len = 2
                        if (p + 1 >= end) fail("opcode is truncated", offset + (p - from))
                        l = (input[p + 1].toInt() and 0xFF) + 16
                    }
                    NOP -> len = 1
                    EOS -> {
                        if (end - p < 8) fail("end-of-stream opcode is truncated", offset + (p - from))
                        ended = true
                        return p + 8
                    }
                    else -> fail("undefined opcode 0x${opc.toString(16)}", offset + (p - from))
                }
                p += len
                if (l > 0) {
                    if (end - p < l) fail("literal run is truncated", offset + (p - from))
                    if (limit >= 0 && out.produced - start + l > limit) fail("output exceeds the block's declared size", offset + (p - from))
                    out.put(input, p, l)
                    p += l
                }
                if (m > 0) {
                    if (d <= 0 || !out.hasDistance(d - 1)) fail("match distance $d reaches before the start of the output", offset + (p - from))
                    if (limit >= 0 && out.produced - start + m > limit) fail("output exceeds the block's declared size", offset + (p - from))
                    out.copy(d - 1, m)
                }
            }
        }
    }
}
