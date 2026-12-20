package io.github.yuroyami.archivekodec.crypto.builtin

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.crypto.CryptoProvider

/**
 * The provider built into ArchiveKodec, on every platform. AES is bitsliced after BearSSL: it
 * uses no lookup tables and no branch on the key or the data. HMAC-SHA1 and PBKDF2 run on the
 * library's SHA-1, and random bytes come from the operating system.
 *
 * ZIP and 7z use it when `ArchiveOpenOptions.crypto` is null, and `ZipEncryption` uses it by
 * default. It is slower than hardware AES, and each call blocks the calling thread. On
 * JavaScript engines the timing is best effort, because those engines make no promise about it.
 * It holds no state, so one instance serves every thread.
 */
@OptIn(ArchiveKodecImplementationApi::class)
public object BuiltInCryptoProvider : CryptoProvider {
    override fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray =
        HmacSha1.pbkdf2(password, salt, iterations, length)

    override fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray = HmacSha1.mac(key, data)

    override fun aesEcbEncrypt(key: ByteArray, blocks: ByteArray): ByteArray = ConstantTimeAes(key).use { it.encryptEcb(blocks) }

    override fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        ConstantTimeAes(key).use { it.decryptCbc(iv, data) }

    override fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        ConstantTimeAes(key).use { it.encryptCbc(iv, data) }

    override fun randomBytes(count: Int): ByteArray {
        require(count >= 0) { "count must not be negative: $count" }
        return secureRandomBytes(count)
    }

    override fun toString(): String = "BuiltInCryptoProvider"
}

/** [count] bytes from the operating system's cryptographically secure random generator. */
internal expect fun secureRandomBytes(count: Int): ByteArray

/** Run [block] and wipe the expanded key, also when it throws. */
private inline fun <T> ConstantTimeAes.use(block: (ConstantTimeAes) -> T): T = try { block(this) } finally { clear() }
