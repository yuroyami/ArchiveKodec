/*
 * Ported from brotli 1.1.0 (c/enc: fast_log.h, bit_cost.h).
 *
 * Copyright 2013 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
 *
 * The log2 for values of 256 and more follows ARM's optimized-routines (math/log2.c and its
 * tables, MIT, Copyright (c) 2018-2024 Arm Limited), in the fused multiply-add build that glibc's
 * x86-64 libm ships: the reference command-line tool links that libm, so its log2, rounding
 * included, is what decides the reference's choices.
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

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * The logarithms and entropies of brotli's encoder (fast_log.h and the entropy helpers of
 * bit_cost.h), on `Double` only and without libm, so every platform computes the same bits.
 */
@InternalArchiveKodecApi
public object BrotliFastLog {
    private const val SPLITTER = 134217729.0
    private const val INV_LN2_HI = 1.4426950407214463
    private const val INV_LN2_LO = 1.6751713164886512e-10
    private const val LOG2_OFF = 0x3fe6000000000000L

    /** Floor of log2 of [n] > 0: `Log2FloorNonZero`. */
    public fun log2FloorNonZero(n: Int): Int = 31 - n.countLeadingZeroBits()

    /** Floor of log2 of [n] > 0, for 64-bit values. */
    public fun log2FloorNonZero(n: Long): Int = 63 - n.countLeadingZeroBits()

    /** log2 of [v] with log2(0) = 0: `FastLog2`, brotli's table below 256 and [log2] above. */
    public fun fastLog2(v: Int): Double = if (v < 256) BrotliEncoderTables.LOG2[v] else log2(v.toLong())

    /** `FastLog2` for 64-bit counts. */
    public fun fastLog2(v: Long): Double = if (v < 256) BrotliEncoderTables.LOG2[v.toInt()] else log2(v)

    /**
     * log2 of [v] >= 256 exactly as the C library brotli is linked with computes it: the
     * table-driven log2 of ARM's optimized-routines (MIT), which glibc ships, in its fused
     * multiply-add build for x86-64; each fused multiply-add is reproduced by [fma].
     */
    public fun log2(v: Long): Double {
        val ix = v.toDouble().toRawBits()
        val tmp = ix - LOG2_OFF
        val i = ((tmp ushr 46) and 63).toInt()
        val k = (tmp shr 52).toInt()
        val z = Double.fromBits(ix - (tmp and (0xFFFL shl 52)))
        val r = fma(z, LOG2_INVC[i], -1.0)
        val t1 = r * INV_LN2_HI
        val t3 = k.toDouble() + LOG2_LOGC[i]
        val hi = t1 + t3
        val t2 = fma(r, INV_LN2_LO, fma(r, INV_LN2_HI, -t1))
        val lo = t3 - hi + t1 + t2
        val r2 = r * r
        val r4 = r2 * r2
        val q01 = fma(r, LOG2_POLY[1], LOG2_POLY[0])
        val q23 = fma(r, LOG2_POLY[3], LOG2_POLY[2])
        val q45 = fma(r, LOG2_POLY[5], LOG2_POLY[4])
        val p = fma(q45, r4, fma(q23, r2, q01))
        return fma(p, r2, lo) + hi
    }

    /**
     * [a] * [b] + [c] with one rounding, from + - * only: the exact product and sum as pairs,
     * the low parts added with rounding to odd, then one final rounding (Boldo and
     * Melquiond's emulation; exact for the normal-range values used here).
     */
    private fun fma(a: Double, b: Double, c: Double): Double {
        val uh = a * b
        val ca = SPLITTER * a
        val aHi = ca - (ca - a)
        val aLo = a - aHi
        val cb = SPLITTER * b
        val bHi = cb - (cb - b)
        val bLo = b - bHi
        val ul = ((aHi * bHi - uh) + aHi * bLo + aLo * bHi) + aLo * bLo
        val th = c + uh
        val bb = th - c
        val tl = (c - (th - bb)) + (uh - bb)
        return th + addRoundToOdd(tl, ul)
    }

    /** [x] + [y] rounded to odd: the nearest result moved to its odd neighbour when inexact. */
    private fun addRoundToOdd(x: Double, y: Double): Double {
        val s = x + y
        val bb = s - x
        val err = (x - (s - bb)) + (y - bb)
        if (err == 0.0) return s
        val bits = s.toRawBits()
        if ((bits and 1L) != 0L) return s
        return Double.fromBits(if ((err > 0.0) == (s > 0.0)) bits + 1 else bits - 1)
    }

    /** Shannon entropy of [population] in bits times its total, and that total: `ShannonEntropy`. */
    public fun shannonEntropy(population: IntArray, offset: Int, size: Int, total: LongArray?): Double {
        var sum = 0L
        var retval = 0.0
        for (i in offset until offset + size) {
            val p = population[i]
            sum += p
            retval -= p.toDouble() * fastLog2(p)
        }
        if (sum != 0L) retval += sum.toDouble() * fastLog2(sum)
        if (total != null) total[0] = sum
        return retval
    }

    /** [shannonEntropy], but at least one bit per symbol: `BitsEntropy`. */
    public fun bitsEntropy(population: IntArray, offset: Int, size: Int): Double {
        val total = LongArray(1)
        var retval = shannonEntropy(population, offset, size, total)
        if (retval < total[0].toDouble()) retval = total[0].toDouble()
        return retval
    }

    /** `1/c` of each of the 64 subintervals of the log2 table: `tab[i].invc`. */
    private val LOG2_INVC = doubleArrayOf(
        1.4463276106642393, 1.4301675812282968, 1.4143648676229383, 1.3989068970611538, 1.3837838957784339,
        1.368983882697786, 1.3544972916324536, 1.3403139676437443, 1.3264249304188642, 1.3128203652112156,
        1.299492412370217, 1.28643198385998, 1.2736319291846832, 1.2610838968062879, 1.248780314313572,
        1.2367150450059063, 1.2248804968401878, 1.2132702353497795, 1.2018780785715362, 1.190697765061355,
        1.1797235410550593, 1.1689498986205256, 1.158371137408455, 1.1479820146386086, 1.1377775576851088,
        1.127753150630225, 1.1179037012282074, 1.1082251967632821, 1.098712461056607, 1.0893619091634283,
        1.0801689912316736, 1.071129489697672, 1.0622406576750423, 1.0534977607927976, 1.044897877982342,
        1.0364370289499079, 1.0281122132034575, 1.0199202450036955, 1.0118577522306755, 1.003921649236766,
        0.9922480467550775, 0.9770993366178549, 0.9624059787315814, 0.9481480598286369, 0.9343065931261065,
        0.9208633936884979, 0.9078013641840602, 0.8951048181512927, 0.882758574260473, 0.8707481902241709,
        0.8590602881746972, 0.8476822044336688, 0.8366013284053287, 0.8258064913621258, 0.8152865101579193,
        0.8050314363208223, 0.7950310492640542, 0.7852760432487271, 0.7757575660314712, 0.7664670566588946,
        0.7573965608078645, 0.7485380168514022, 0.7398844213755009, 0.7314286113178112,
    )

    /** `log2(c)` of each subinterval: `tab[i].logc`. */
    private val LOG2_LOGC = doubleArrayOf(
        -0.5323943771486483, -0.516184206053822, -0.5001543441974263, -0.4842999484799293, -0.46861865624623533,
        -0.4531054615783887, -0.43775750882059583, -0.4225709906127122, -0.40754302793970965, -0.3926695240384106,
        -0.3779482100565019, -0.36337518101890964, -0.3489484089425332, -0.33466425780738973, -0.3205197000629596,
        -0.3065131231801388, -0.2926410022678283, -0.2789009220805383, -0.2652905529862437, -0.2518072602367738,
        -0.23844881494437686, -0.22521309705462045, -0.21209756102439314, -0.1991000395789797, -0.18621852970682085,
        -0.17345131655361, -0.16079591649577196, -0.14825107384353942, -0.13581387465410444, -0.12348332762257996,
        -0.11125703807351783, -0.09913289918449664, -0.08711065531497297, -0.07518724771330199, -0.06336194888240243,
        -0.0516324649456692, -0.039997735929773626, -0.028456341769015125, -0.017006489068080555,
        -0.005646678981520381, 0.011227277611396858, 0.033422853921138085, 0.05528248992573026, 0.07681573143713649,
        0.09803204623631245, 0.11894094059630334, 0.13955143862290242, 0.15987146080919956, 0.17990916589428707,
        0.19967252559081317, 0.2191687127685782, 0.23840459427242422, 0.25738780610663525, 0.27612433583180973,
        0.2946209507022104, 0.31288297359969874, 0.33091689015759584, 0.3487282100279572, 0.36632223233368677,
        0.383704309808536, 0.4008792246509074, 0.41785250494945103, 0.4346281724315304, 0.45121103315341315,
    )

    /** The log2 polynomial: log2(1 + r) - r / ln 2 = r^2 * poly(r). */
    private val LOG2_POLY = doubleArrayOf(
        -0.7213475204444882, 0.4808983469629985, -0.36067375954075914, 0.2885390073180969, -0.2404693555628422,
        0.2061202382173603,
    )
}
