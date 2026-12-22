package io.github.yuroyami.archivekodec.crypto.builtin

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.crypto.AesKey
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.Hasher

/**
 * The provider that comes with ArchiveKodec, on every platform. On the JVM and Android it runs
 * `javax.crypto`, which uses the processor's AES and SHA instructions. Elsewhere, or when the
 * runtime refuses an algorithm, it is [KotlinCryptoProvider]. Random bytes come from the operating system.
 *
 * ZIP, 7z and RAR use it when `ArchiveOpenOptions.crypto` is null, and `ZipEncryption` uses it by
 * default. Each call blocks the calling thread. It holds no state, so one instance serves every thread.
 */
@OptIn(ArchiveKodecImplementationApi::class)
public object BuiltInCryptoProvider : CryptoProvider {
    override fun aes(key: ByteArray): AesKey {
        checkAesKey(key)
        return platformAes(key) ?: ConstantTimeAes(key)
    }

    override fun hasher(hash: CryptoHash): Hasher = platformHasher(hash) ?: KotlinHasher(hash, null)

    override fun hmac(hash: CryptoHash, key: ByteArray): Hasher = platformHmac(hash, key) ?: KotlinHasher(hash, key)

    override fun randomBytes(count: Int): ByteArray = KotlinCryptoProvider.randomBytes(count)

    override fun toString(): String = "BuiltInCryptoProvider"
}

/**
 * The same primitives in Kotlin code on every platform. AES is bitsliced after BearSSL: it uses no
 * lookup tables and no branch on the key or the data. It is slower than the platform's AES. Choose
 * it when timing must not depend on the runtime's own AES. On JavaScript engines the timing is best
 * effort, because those engines make no promise about it.
 */
@OptIn(ArchiveKodecImplementationApi::class)
public object KotlinCryptoProvider : CryptoProvider {
    override fun aes(key: ByteArray): AesKey = ConstantTimeAes(key)

    override fun hasher(hash: CryptoHash): Hasher = KotlinHasher(hash, null)

    override fun hmac(hash: CryptoHash, key: ByteArray): Hasher = KotlinHasher(hash, key)

    override fun randomBytes(count: Int): ByteArray {
        require(count >= 0) { "count must not be negative: $count" }
        return secureRandomBytes(count)
    }

    override fun toString(): String = "KotlinCryptoProvider"
}

/** [count] bytes from the operating system's cryptographically secure random generator. */
internal expect fun secureRandomBytes(count: Int): ByteArray

/** The runtime's AES for [key], or null when it has none. */
internal expect fun platformAes(key: ByteArray): AesKey?

/** The runtime's [hash], or null when it has none. */
internal expect fun platformHasher(hash: CryptoHash): Hasher?

/** The runtime's HMAC, or null when it has none. */
internal expect fun platformHmac(hash: CryptoHash, key: ByteArray): Hasher?

internal fun checkAesKey(key: ByteArray) {
    require(key.size == 16 || key.size == 24 || key.size == 32) { "an AES key is 16, 24 or 32 bytes, not ${key.size}" }
}

/** Reject a range that is not whole blocks inside [data], or an [iv] that is not one block. */
internal fun checkBlocks(iv: ByteArray?, data: ByteArray, offset: Int, length: Int) {
    require(iv == null || iv.size == 16) { "an AES-CBC IV is 16 bytes, not ${iv?.size}" }
    require(length % 16 == 0) { "AES input must be a multiple of 16 bytes, not $length" }
    require(offset >= 0 && length >= 0 && length <= data.size - offset) { "invalid range: offset $offset, length $length, size ${data.size}" }
}
