package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * Shared slicing-by-16 implementation for the reflected 32-bit CRC polynomials: 16 tables of 256
 * entries (16 KiB), four 32-bit reads per step.
 */
internal class Crc32Tables(polynomial: Int) {
    private val t0 = IntArray(256)
    private val t1 = IntArray(256)
    private val t2 = IntArray(256)
    private val t3 = IntArray(256)
    private val t4 = IntArray(256)
    private val t5 = IntArray(256)
    private val t6 = IntArray(256)
    private val t7 = IntArray(256)
    private val t8 = IntArray(256)
    private val t9 = IntArray(256)
    private val t10 = IntArray(256)
    private val t11 = IntArray(256)
    private val t12 = IntArray(256)
    private val t13 = IntArray(256)
    private val t14 = IntArray(256)
    private val t15 = IntArray(256)

    init {
        val tables = arrayOf(t0, t1, t2, t3, t4, t5, t6, t7, t8, t9, t10, t11, t12, t13, t14, t15)
        for (n in 0 until 256) {
            var c = n
            repeat(8) { c = if (c and 1 != 0) polynomial xor (c ushr 1) else c ushr 1 }
            t0[n] = c
        }
        for (n in 0 until 256) {
            var c = t0[n]
            for (slice in 1 until 16) {
                c = (c ushr 8) xor t0[c and 0xFF]
                tables[slice][n] = c
            }
        }
    }

    /** Update unfinalized [initial] over a slice already checked by the public checksum. */
    fun update(data: ByteArray, offset: Int, end: Int, initial: Int): Int {
        var c = initial
        var i = offset
        // The tables in locals: Kotlin/Native reloads fields on every step otherwise.
        val t0 = t0; val t1 = t1; val t2 = t2; val t3 = t3; val t4 = t4; val t5 = t5; val t6 = t6; val t7 = t7
        val t8 = t8; val t9 = t9; val t10 = t10; val t11 = t11; val t12 = t12; val t13 = t13; val t14 = t14; val t15 = t15
        while (end - i >= 16) {
            val a = c xor readI32Le(data, i)
            val b = readI32Le(data, i + 4)
            val d = readI32Le(data, i + 8)
            val e = readI32Le(data, i + 12)
            c = t15[a and 0xFF] xor t14[(a ushr 8) and 0xFF] xor t13[(a ushr 16) and 0xFF] xor t12[a ushr 24] xor
                t11[b and 0xFF] xor t10[(b ushr 8) and 0xFF] xor t9[(b ushr 16) and 0xFF] xor t8[b ushr 24] xor
                t7[d and 0xFF] xor t6[(d ushr 8) and 0xFF] xor t5[(d ushr 16) and 0xFF] xor t4[d ushr 24] xor
                t3[e and 0xFF] xor t2[(e ushr 8) and 0xFF] xor t1[(e ushr 16) and 0xFF] xor t0[e ushr 24]
            i += 16
        }
        while (i < end) {
            c = (c ushr 8) xor t0[(c xor data[i].toInt()) and 0xFF]
            i++
        }
        return c
    }
}
