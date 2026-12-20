package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.ConstantTimeAes
import io.github.yuroyami.archivekodec.crypto.builtin.HmacSha1
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.crypto.constantTimeEquals
import io.github.yuroyami.archivekodec.crypto.utf8

/**
 * PKWARE's traditional ZIP encryption: three 32-bit keys stirred with CRC-32 and a linear
 * congruence. It is broken, and written only when a caller asks for it by name, for tools
 * that read nothing else.
 */
@ArchiveKodecSpi public class ZipCrypto(password: ByteArray) {
    private var k0 = 0x12345678
    private var k1 = 0x23456789
    private var k2 = 0x34567890

    init { for (b in password) update(b.toInt() and 0xFF) }

    private fun update(plain: Int) {
        k0 = crc(k0, plain)
        k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
        k2 = crc(k2, k1 ushr 24)
    }

    private fun decryptByte(cipher: Int): Int {
        val t = (k2 or 2) and 0xFFFF
        val plain = (cipher xor ((t * (t xor 1)) ushr 8)) and 0xFF
        update(plain)
        return plain
    }

    private fun encryptByte(plain: Int): Int {
        val t = (k2 or 2) and 0xFFFF
        val cipher = (plain xor ((t * (t xor 1)) ushr 8)) and 0xFF
        update(plain)
        return cipher
    }

    /**
     * Encrypt [data] behind a 12-byte header of [random] bytes whose last byte is [check], the
     * high byte of the plaintext's CRC-32, which readers compare to test the password.
     */
    public fun encrypt(data: ByteArray, random: ByteArray, check: Int): ByteArray {
        require(random.size >= 11) { "ZipCrypto needs 11 random header bytes" }
        val out = ByteArray(12 + data.size)
        for (i in 0 until 11) out[i] = encryptByte(random[i].toInt() and 0xFF).toByte()
        out[11] = encryptByte(check and 0xFF).toByte()
        for (i in data.indices) out[12 + i] = encryptByte(data[i].toInt() and 0xFF).toByte()
        return out
    }

    /**
     * Decrypt [data]: a 12-byte header, then the payload. The header's last byte must match
     * [check] (the CRC's high byte) or, for streamed entries, [timeCheck] (the DOS time's
     * high byte); otherwise the password is wrong.
     */
    public fun decrypt(data: ByteArray, check: Int, timeCheck: Int?): ByteArray {
        if (data.size < 12) throw ArchiveFormatException("ZIP: encrypted data is shorter than its 12-byte header")
        header(data, check, timeCheck)
        return ByteArray(data.size - 12) { decryptByte(data[12 + it].toInt() and 0xFF).toByte() }
    }

    /** Decrypt the 12-byte [head] and test the password with it, as [decrypt] does. */
    public fun header(head: ByteArray, check: Int, timeCheck: Int?) {
        var last = 0
        for (i in 0 until 12) last = decryptByte(head[i].toInt() and 0xFF)
        if (last != check && last != timeCheck) throw ArchivePasswordException("ZIP: wrong password")
    }

    /** Decrypt the next [length] payload bytes in place, after [header]. */
    public fun decryptInPlace(data: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) data[i] = decryptByte(data[i].toInt() and 0xFF).toByte()
    }

    private companion object {
        val TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }

        fun crc(crc: Int, b: Int) = TABLE[(crc xor b) and 0xFF] xor (crc ushr 8)
    }
}

/**
 * WinZip AES (AE-1 and AE-2): PBKDF2-HMAC-SHA1 with 1000 iterations derives an AES key,
 * an HMAC key and a 2-byte password verifier from a random salt. Data is AES in counter
 * mode with a little-endian counter starting at 1, followed by the first 10 bytes of
 * HMAC-SHA1 over the ciphertext.
 */
internal object WinZipAes {
    private const val ITERATIONS = 1000
    private const val MAC_SIZE = 10
    private const val CHUNK_BLOCKS = 4096

    fun keyBytes(strength: Int): Int = when (strength) {
        1 -> 16
        2 -> 24
        3 -> 32
        else -> throw ArchiveUnsupportedException("ZIP: unknown WinZip AES strength $strength")
    }

    fun overhead(strength: Int): Int = keyBytes(strength) / 2 + 2 + MAC_SIZE

    /**
     * Check the password and the authentication code, then decrypt. Nothing is decrypted, let
     * alone decompressed, unless the HMAC over the ciphertext matches.
     */
    fun decrypt(crypto: CryptoProvider, password: CharArray, strength: Int, data: ByteArray): ByteArray {
        val keyLength = keyBytes(strength)
        val saltLength = keyLength / 2
        if (data.size < saltLength + 2 + MAC_SIZE) throw ArchiveFormatException("ZIP: WinZip AES data is shorter than its salt and tag")
        val salt = data.copyOfRange(0, saltLength)
        val material = derive(crypto, password, salt, keyLength)
        try {
            if (!constantTimeEquals(material, 2 * keyLength, data, saltLength, 2)) throw ArchivePasswordException("ZIP: wrong password")
            val cipher = data.copyOfRange(saltLength + 2, data.size - MAC_SIZE)
            val mac = hmac(crypto, material, keyLength, cipher)
            if (!constantTimeEquals(mac, 0, data, data.size - MAC_SIZE, MAC_SIZE)) {
                throw ArchiveAuthenticationException("ZIP: WinZip AES authentication code does not match; the data was altered")
            }
            counterMode(crypto, material.copyOf(keyLength), cipher)
            return cipher
        } finally {
            material.fill(0)
        }
    }

    fun saltLength(strength: Int): Int = keyBytes(strength) / 2

    /**
     * The key material for streaming: derived from [password] and the salt at the start of
     * [head], with the verifier after it checked. The caller wipes it when done.
     */
    fun keys(crypto: CryptoProvider, password: CharArray, strength: Int, head: ByteArray): ByteArray {
        val keyLength = keyBytes(strength)
        val saltLength = keyLength / 2
        val material = derive(crypto, password, head.copyOfRange(0, saltLength), keyLength)
        if (!constantTimeEquals(material, 2 * keyLength, head, saltLength, 2)) {
            material.fill(0)
            throw ArchivePasswordException("ZIP: wrong password")
        }
        return material
    }

    /**
     * HMAC-SHA1 over ciphertext fed in pieces, with the HMAC key from [material]. Computed with
     * the built-in SHA-1 whatever the provider: HMAC-SHA1 has one answer, and a provider's
     * one-shot [CryptoProvider.hmacSha1] would need the whole ciphertext in memory.
     */
    class Mac(material: ByteArray, strength: Int) {
        private val key = material.copyOfRange(keyBytes(strength), 2 * keyBytes(strength)).let { bytes ->
            try { HmacSha1.Key(bytes) } finally { bytes.fill(0) }
        }
        private val inner = Sha1.resume(key.inner, 64)

        fun update(data: ByteArray, offset: Int, length: Int) = inner.update(data, offset, length)

        /** Wipe the key state, when [check] is not reached. */
        fun clear() = key.clear()

        /** Compare with the [MAC_SIZE]-byte [tag], and wipe the key state. */
        fun check(tag: ByteArray) {
            try {
                val mac = Sha1.resume(key.outer, 64).apply { update(inner.digest()) }.digest()
                if (!constantTimeEquals(mac, 0, tag, 0, MAC_SIZE)) {
                    throw ArchiveAuthenticationException("ZIP: WinZip AES authentication code does not match; the data was altered")
                }
            } finally {
                key.clear()
            }
        }
    }

    const val TAG_SIZE: Int = MAC_SIZE

    /**
     * XOR `data[offset, offset + length)` with the keystream from block [firstBlock] on, counted
     * from 1 as the format does. [offset] and every piece but the last are whole blocks.
     */
    fun xorKeystream(crypto: CryptoProvider, material: ByteArray, strength: Int, data: ByteArray, offset: Int, length: Int, firstBlock: Long) {
        val key = material.copyOf(keyBytes(strength))
        val piece = data.copyOfRange(offset, offset + length)
        counterMode(crypto, key, piece, firstBlock)
        piece.copyInto(data, offset)
        piece.fill(0)
    }

    /** Encrypt [plain] with a fresh salt: salt, verifier, ciphertext and tag. */
    fun encrypt(crypto: CryptoProvider, password: CharArray, strength: Int, plain: ByteArray): ByteArray {
        val keyLength = keyBytes(strength)
        val saltLength = keyLength / 2
        val salt = crypto.randomBytes(saltLength)
        require(salt.size == saltLength) { "crypto provider returned ${salt.size} random bytes, not $saltLength" }
        val material = derive(crypto, password, salt, keyLength)
        try {
            val cipher = plain.copyOf()
            counterMode(crypto, material.copyOf(keyLength), cipher)
            val mac = hmac(crypto, material, keyLength, cipher)
            return salt + material.copyOfRange(2 * keyLength, 2 * keyLength + 2) + cipher + mac.copyOf(MAC_SIZE)
        } finally {
            material.fill(0)
        }
    }

    /** HMAC-SHA1 of [cipher] with the HMAC key from [material]. The key copy is wiped afterwards. */
    private fun hmac(crypto: CryptoProvider, material: ByteArray, keyLength: Int, cipher: ByteArray): ByteArray {
        val key = material.copyOfRange(keyLength, 2 * keyLength)
        try {
            return crypto.hmacSha1(key, cipher)
        } finally {
            key.fill(0)
        }
    }

    /** The AES key, the HMAC key and the 2-byte verifier, in that order. */
    private fun derive(crypto: CryptoProvider, password: CharArray, salt: ByteArray, keyLength: Int): ByteArray {
        val utf8 = password.utf8()
        try {
            val material = crypto.pbkdf2HmacSha1(utf8, salt, ITERATIONS, 2 * keyLength + 2)
            check(material.size == 2 * keyLength + 2) { "crypto provider returned ${material.size} PBKDF2 bytes, not ${2 * keyLength + 2}" }
            return material
        } finally {
            utf8.fill(0)
        }
    }

    /** XOR [data] in place with the keystream of counter blocks 1, 2, 3, ... (little-endian). */
    private fun counterMode(crypto: CryptoProvider, key: ByteArray, data: ByteArray, first: Long = 1) {
        // A 64-bit counter: an entry would need 2^64 blocks to wrap it, and its upper 8 bytes stay zero.
        var counter = first
        var position = 0
        try {
            // The built-in provider XORs the keystream in place, with no counter or keystream arrays.
            if (crypto === BuiltInCryptoProvider) {
                ConstantTimeAes(key).let { aes -> try { aes.xorCounterKeystream(data, counter) } finally { aes.clear() } }
                return
            }
            while (position < data.size) {
                val blocks = minOf(CHUNK_BLOCKS, (data.size - position + 15) / 16)
                val counters = ByteArray(blocks * 16)
                for (b in 0 until blocks) {
                    for (i in 0 until 8) counters[16 * b + i] = (counter ushr (8 * i)).toByte()
                    counter++
                }
                val stream = crypto.aesEcbEncrypt(key, counters)
                if (stream.size != counters.size) throw IllegalStateException("crypto provider returned ${stream.size} bytes for ${counters.size}")
                val n = minOf(stream.size, data.size - position)
                for (i in 0 until n) data[position + i] = (data[position + i].toInt() xor stream[i].toInt()).toByte()
                position += n
            }
        } finally {
            key.fill(0)
        }
    }
}
