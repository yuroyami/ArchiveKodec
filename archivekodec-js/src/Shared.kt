package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// What the root module and the subpath modules share. Nothing here is exported, and nothing here
// may use the umbrella module: each subpath imports only its own module (design/stage-9-release.md, D3).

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

/** [codec]'s decoding of [data], within [maxBytes]. */
internal fun decodeWith(codec: Codec, data: ByteArray, maxBytes: Double): ByteArray =
    kinded { codec.decompress(data, limits(maxBytes)) }


/** Open options with the limits of [maxBytes] and, when given, [password]. */
internal fun openOptions(password: String?, maxBytes: Double): ArchiveOpenOptions {
    val capped = limits(maxBytes)
    return ArchiveOpenOptions {
        limits = capped
        if (password != null) this.password = ArchivePasswordProvider.of(password.toCharArray())
    }
}
