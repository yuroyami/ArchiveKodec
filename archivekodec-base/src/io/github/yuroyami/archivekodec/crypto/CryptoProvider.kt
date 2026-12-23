package io.github.yuroyami.archivekodec.crypto

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi

/** A hash function encrypted archives use. */
public enum class CryptoHash(
    /** Bytes in one hash value. */
    public val size: Int,
) {
    SHA1(20),
    SHA256(32),
}

/**
 * The cryptographic primitives encrypted archives need. `BuiltInCryptoProvider`, from the
 * `crypto.builtin` package, works on every platform, so a reader or writer needs no other
 * artifact for AES.
 * `CryptographyKotlinProvider` from the `archivekodec-crypto` artifact uses the platform's own
 * AES instead, also on native targets.
 *
 * WinZip AES uses [aes], [hmac], [pbkdf2] and, when writing, [randomBytes]. 7z and RAR use [aes]
 * and derive their keys with [hasher] or [hmac]; writing 7z also uses [randomBytes]. ZipCrypto
 * needs random bytes only.
 *
 * Implementations must be thread-safe if shared between readers on different threads. The
 * [AesKey] and [Hasher] objects they return belong to one thread.
 * Calling is stable; implementing requires opting in to [ArchiveKodecImplementationApi],
 * because members may be added.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface CryptoProvider {
    /**
     * An AES key ready for use. The provider copies what it needs of [key], so the caller can wipe it.
     * @throws IllegalArgumentException if [key] is not 16, 24 or 32 bytes.
     */
    @Throws(IllegalArgumentException::class)
    public fun aes(key: ByteArray): AesKey

    /** A plain [hash] over data that arrives in pieces. */
    public fun hasher(hash: CryptoHash): Hasher

    /** HMAC (RFC 2104) with [hash] under [key], over data that arrives in pieces. An empty [key] is valid. */
    public fun hmac(hash: CryptoHash, key: ByteArray): Hasher

    /**
     * PBKDF2 (RFC 8018) with HMAC over [hash], returning [length] bytes of key material. The library
     * always passes the UTF-8 bytes of the password text as [password]. The default runs [hmac].
     * @throws IllegalArgumentException if [iterations] is below 1 or [length] is negative.
     */
    @Throws(IllegalArgumentException::class)
    public fun pbkdf2(hash: CryptoHash, password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        require(iterations >= 1) { "PBKDF2 needs at least 1 iteration, not $iterations" }
        require(length >= 0) { "PBKDF2 output length must not be negative: $length" }
        val out = ByteArray(length)
        val u = ByteArray(hash.size)
        val t = ByteArray(hash.size)
        val number = ByteArray(4)
        hmac(hash, password).use { mac ->
            var offset = 0
            var index = 1
            while (offset < length) {
                for (i in 0 until 4) number[i] = (index ushr (24 - 8 * i)).toByte()
                mac.update(salt)
                mac.update(number)
                mac.finishInto(u, 0)
                u.copyInto(t)
                for (round in 2..iterations) {
                    mac.update(u)
                    mac.finishInto(u, 0)
                    for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
                val n = minOf(t.size, length - offset)
                t.copyInto(out, offset, 0, n)
                offset += n
                index++
            }
        }
        u.fill(0)
        t.fill(0)
        return out
    }

    /**
     * [count] bytes from a cryptographically secure random generator.
     * @throws IllegalArgumentException if [count] is negative.
     */
    @Throws(IllegalArgumentException::class)
    public fun randomBytes(count: Int): ByteArray
}

/**
 * One AES key from [CryptoProvider.aes]. Every operation works in place on a range of whole
 * 16-byte blocks. [close] wipes the key, and the object must not be used afterwards.
 * Each throws [IllegalArgumentException] for a range outside the array, and for an IV that is not one block.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface AesKey : AutoCloseable {
    /** Encrypt [length] bytes of [data] from [offset], each block on its own (ECB). */
    @Throws(IllegalArgumentException::class)
    public fun encryptBlocks(data: ByteArray, offset: Int, length: Int)

    /**
     * Decrypt [length] bytes of [data] from [offset] in CBC mode without padding. [iv] is 16 bytes.
     * On return it holds the last ciphertext block, so the next call continues the same stream.
     */
    @Throws(IllegalArgumentException::class)
    public fun decryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int)

    /** Encrypt in CBC mode without padding, with [iv] as in [decryptCbc]. The default chains [encryptBlocks]. */
    @Throws(IllegalArgumentException::class)
    public fun encryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        checkAesRange(iv, data, offset, length)
        for (at in offset until offset + length step 16) {
            for (k in 0 until 16) data[at + k] = (data[at + k].toInt() xor iv[k].toInt()).toByte()
            encryptBlocks(data, at, 16)
            data.copyInto(iv, 0, at, at + 16)
        }
    }

    /**
     * XOR [length] bytes of [data] from [offset] with the keystream of WinZip AES: the encrypted
     * counter blocks [firstBlock], [firstBlock] + 1 and so on, each a little-endian number.
     * [length] can be any size. The default builds the counter blocks for [encryptBlocks].
     */
    @Throws(IllegalArgumentException::class)
    public fun xorCounter(data: ByteArray, offset: Int, length: Int, firstBlock: Long) {
        require(offset >= 0 && length >= 0 && length <= data.size - offset) { "invalid range: offset $offset, length $length, size ${data.size}" }
        val blocks = ByteArray(minOf(COUNTER_CHUNK.toLong(), (length.toLong() + 15) / 16 * 16).toInt())
        var counter = firstBlock
        var done = 0
        while (done < length) {
            val n = minOf(blocks.size, length - done)
            val whole = (n + 15) / 16 * 16
            blocks.fill(0, 0, whole)
            for (at in 0 until whole step 16) {
                for (i in 0 until 8) blocks[at + i] = (counter ushr (8 * i)).toByte()
                counter++
            }
            encryptBlocks(blocks, 0, whole)
            for (i in 0 until n) data[offset + done + i] = (data[offset + done + i].toInt() xor blocks[i].toInt()).toByte()
            done += n
        }
        blocks.fill(0)
    }

    /** Wipe the key. */
    override fun close()
}

private const val COUNTER_CHUNK = 1 shl 14

/**
 * A hash or an HMAC over data that arrives in pieces. After [finishInto] or [finish] the object is
 * ready for the next message, under the same key. [close] wipes its state. A range outside the
 * array throws [IllegalArgumentException] and leaves the message as it was.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface Hasher : AutoCloseable {
    /** Bytes in the result. */
    public val size: Int

    /** Feed [length] bytes of [data] from [offset]. */
    @Throws(IllegalArgumentException::class)
    public fun update(data: ByteArray, offset: Int, length: Int)

    /** Feed all of [data]. */
    @Throws(IllegalArgumentException::class)
    public fun update(data: ByteArray): Unit = update(data, 0, data.size)

    /** Write the [size] bytes of the result to [out] at [offset], and start again. */
    @Throws(IllegalArgumentException::class)
    public fun finishInto(out: ByteArray, offset: Int)

    /** The result as a new array. The object starts again. */
    public fun finish(): ByteArray = ByteArray(size).also { finishInto(it, 0) }

    /** Wipe the state. The object must not be used afterwards. */
    override fun close()
}

/** Reject a CBC call whose [iv] is not one block or whose range is not whole blocks inside [data]. */
private fun checkAesRange(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
    require(iv.size == 16) { "an AES-CBC IV is 16 bytes, not ${iv.size}" }
    require(length % 16 == 0) { "AES input must be a multiple of 16 bytes, not $length" }
    require(offset >= 0 && length >= 0 && length <= data.size - offset) { "invalid range: offset $offset, length $length, size ${data.size}" }
}
