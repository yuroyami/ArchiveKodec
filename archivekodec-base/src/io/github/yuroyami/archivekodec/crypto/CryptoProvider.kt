package io.github.yuroyami.archivekodec.crypto

import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation

/**
 * The cryptographic primitives encrypted archives need. `BuiltInCryptoProvider`, from the
 * `crypto.builtin` package, works on every platform, so a reader or writer needs no other
 * artifact for AES.
 * `CryptographyKotlinProvider` from the `archivekodec-crypto` artifact uses the platform's own
 * AES instead, which is faster where the platform has hardware AES.
 *
 * WinZip AES uses [pbkdf2HmacSha1], [hmacSha1], [aesEcbEncrypt] (for its little-endian
 * counter mode) and, when writing, [randomBytes]. 7z AES uses [aesCbcDecrypt] and, when
 * writing, [aesCbcEncrypt] and [randomBytes] for its salt and IVs; its key derivation is
 * iterated SHA-256, which the library computes itself. ZipCrypto needs no provider.
 *
 * Implementations must be thread-safe if shared between readers on different threads.
 * Calling is stable; implementing requires opting in to [ExperimentalArchiveImplementation],
 * because members may be added.
 */
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface CryptoProvider {
    /**
     * PBKDF2 with HMAC-SHA1 (RFC 8018), returning [length] bytes of key material. The library
     * always passes the UTF-8 bytes of the password text as [password].
     */
    public fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray

    /** HMAC-SHA1 of [data] under [key], 20 bytes. */
    public fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray

    /** AES encryption of [blocks], a multiple of 16 bytes, in ECB mode without padding. [key] is 16, 24 or 32 bytes. */
    public fun aesEcbEncrypt(key: ByteArray, blocks: ByteArray): ByteArray

    /** AES-CBC decryption of [data], a multiple of 16 bytes, without padding. */
    public fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray

    /** [count] bytes from a cryptographically secure random generator. */
    public fun randomBytes(count: Int): ByteArray

    /**
     * AES-CBC encryption of [data], a multiple of 16 bytes, without padding, under [key] (16, 24
     * or 32 bytes) and the 16-byte [iv]. 7z AES writes with it. The default chains the blocks
     * itself over [aesEcbEncrypt], one block per call; providers override it with their own CBC.
     */
    public fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        require(iv.size == 16) { "an AES-CBC IV is 16 bytes, not ${iv.size}" }
        require(data.size % 16 == 0) { "AES-CBC input must be a multiple of 16 bytes, not ${data.size}" }
        val out = ByteArray(data.size)
        val block = iv.copyOf()
        var offset = 0
        while (offset < data.size) {
            for (k in 0 until 16) block[k] = (block[k].toInt() xor data[offset + k].toInt()).toByte()
            val cipher = aesEcbEncrypt(key, block)
            cipher.copyInto(out, offset)
            cipher.copyInto(block)
            offset += 16
        }
        block.fill(0)
        return out
    }
}
