package io.github.yuroyami.archivekodec.crypto.builtin

import io.github.yuroyami.archivekodec.crypto.AesKey
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.Hasher

internal actual fun platformAes(key: ByteArray): AesKey? = null

internal actual fun platformHasher(hash: CryptoHash): Hasher? = null

internal actual fun platformHmac(hash: CryptoHash, key: ByteArray): Hasher? = null
