package io.github.yuroyami.archivekodec.codec.brotli.encoder

/**
 * IEEE single precision on `Double`: the C encoder keeps some costs in `float`, and a Kotlin
 * `Float` is not a 32-bit float on every target, so values are rounded by bit manipulation.
 * One C float operation `a op b` (operands already single) is `f32(a op b)` in Double: the
 * double result rounded once more to single equals the single-precision result for + - * /.
 */
internal object BrotliFloat32 {
    private const val MANTISSA_DROP = 52 - 23
    private const val MAX_FLOAT = 3.4028234663852886E38
    private const val TWO_POW_149 = 7.1362384635297994E44
    private const val TWO_POW_MINUS_149 = 1.401298464324817E-45

    /** [x] rounded to the nearest single-precision value, ties to even (C's `(float)x`). */
    fun f32(x: Double): Double {
        if (x != x || x == 0.0) return x
        val bits = x.toRawBits()
        val exponent = ((bits ushr 52) and 0x7FF).toInt() - 1023
        if (exponent > 127) return if (x > 0) Double.POSITIVE_INFINITY else Double.NEGATIVE_INFINITY
        if (exponent < -126) return subnormal(x)
        val half = 1L shl (MANTISSA_DROP - 1)
        val low = bits and ((1L shl MANTISSA_DROP) - 1)
        var r = bits and ((1L shl MANTISSA_DROP) - 1).inv()
        if (low > half || (low == half && (r and (1L shl MANTISSA_DROP)) != 0L)) r += 1L shl MANTISSA_DROP
        val y = Double.fromBits(r)
        return if (y > MAX_FLOAT) Double.POSITIVE_INFINITY else if (y < -MAX_FLOAT) Double.NEGATIVE_INFINITY else y
    }

    /** Rounding below the normal single range: to a multiple of 2^-149, ties to even. */
    private fun subnormal(x: Double): Double {
        val scaled = x * TWO_POW_149
        val neg = scaled < 0
        val a = if (neg) -scaled else scaled
        var n = a.toLong()
        val frac = a - n
        if (frac > 0.5 || (frac == 0.5 && (n and 1L) != 0L)) n++
        val r = n.toDouble() * TWO_POW_MINUS_149
        return if (neg) -r else r
    }
}
