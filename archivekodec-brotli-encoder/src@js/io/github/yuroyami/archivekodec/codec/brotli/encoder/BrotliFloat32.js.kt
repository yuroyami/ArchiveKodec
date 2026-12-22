package io.github.yuroyami.archivekodec.codec.brotli.encoder

// `toFloat` leaves a number as it is on JavaScript.

@JsName("Math")
private external object JsMath {
    fun fround(x: Double): Double
}

internal actual fun roundToSingle(x: Double): Double = JsMath.fround(x)
