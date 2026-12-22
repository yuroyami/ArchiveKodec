package io.github.yuroyami.archivekodec.js

import org.khronos.webgl.Uint8Array
import kotlin.test.assertContentEquals

internal fun assertBytes(expected: Uint8Array, actual: Uint8Array, message: String? = null) =
    assertContentEquals(expected.bytes(), actual.bytes(), message)
