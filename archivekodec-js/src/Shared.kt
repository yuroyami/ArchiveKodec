package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array

// What the root module and the subpath modules share. Nothing here is exported, and nothing here
// may use the umbrella module: each subpath imports only its own module.

internal const val DEFAULT_MAX_BYTES: Double = 2.0 * 1024 * 1024 * 1024

/** Run [block], giving an [ArchiveException] it throws the `kind` JavaScript callers read. */
internal inline fun <T> kinded(block: () -> T): T =
    try {
        block()
    } catch (failure: ArchiveException) {
        failure.asDynamic().kind = failure.kind.name.lowercase()
        throw failure
    }

/** [ArchiveLimits.DEFAULT] with its output cap replaced by [maxBytes]. */
internal fun limits(maxBytes: Double): ArchiveLimits {
    require(maxBytes >= 0 && maxBytes <= Long.MAX_VALUE.toDouble()) { "maxBytes must be a non-negative number, not $maxBytes" }
    val cap = maxBytes.toLong()
    return if (cap == ArchiveLimits.DEFAULT.maxUncompressedBytes) ArchiveLimits.DEFAULT
    else ArchiveLimits.DEFAULT.copy { maxUncompressedBytes = cap }
}

/** This array's bytes, without a copy: a Kotlin `ByteArray` is an `Int8Array`. */
internal fun Uint8Array.bytes(): ByteArray {
    // JavaScript can pass anything here, and a view over a missing buffer would be an empty array.
    require(asDynamic().buffer != null) { "the data must be a Uint8Array" }
    return Int8Array(buffer, byteOffset, length).unsafeCast<ByteArray>()
}

/** These bytes as JavaScript code expects them, without a copy. */
internal fun ByteArray.toUint8(): Uint8Array {
    val signed = unsafeCast<Int8Array>()
    return Uint8Array(signed.buffer, signed.byteOffset, signed.length)
}

/** [data] encoded by [codec], at its default level or at [level]. */
internal fun encodeWith(codec: Codec, data: Uint8Array, level: Int? = null): Uint8Array = kinded {
    if (level == null) return@kinded codec.compress(data.bytes()).toUint8()
    val levels = requireNotNull(codec.levels) { "${codec.id.name} has no levels" }
    require(level in levels) { "${codec.id.name} levels are ${levels.first} to ${levels.last}, not $level" }
    codec.compress(data.bytes(), LevelOptions(level)).toUint8()
}

/** [codec]'s decoding of [data], within [maxBytes]. */
internal fun decodeWith(codec: Codec, data: Uint8Array, maxBytes: Double): Uint8Array =
    kinded { codec.decompress(data.bytes(), limits(maxBytes)).toUint8() }

/** Open options with the limits of [maxBytes] and, when given, [password]. */
internal fun openOptions(password: String?, maxBytes: Double): ArchiveOpenOptions {
    val capped = limits(maxBytes)
    return ArchiveOpenOptions {
        limits = capped
        if (password != null) this.password = ArchivePasswordProvider.of(password.toCharArray())
    }
}
