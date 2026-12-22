package io.github.yuroyami.archivekodec.codec.brotli.encoder

/**
 * IEEE single precision on `Double`: the C encoder keeps some costs in `float`, and a Kotlin
 * `Float` is not a 32-bit float on JavaScript, so values stay in `Double` and are rounded.
 * One C float operation `a op b` (operands already single) is `f32(a op b)` in Double: the
 * double result rounded once more to single equals the single-precision result for + - * /.
 */
internal object BrotliFloat32 {
    /** [x] rounded to the nearest single-precision value, ties to even (C's `(float)x`). */
    fun f32(x: Double): Double = roundToSingle(x)
}

/** [x] rounded to the nearest single-precision value, ties to even, in the platform's own instruction. */
internal expect fun roundToSingle(x: Double): Double
