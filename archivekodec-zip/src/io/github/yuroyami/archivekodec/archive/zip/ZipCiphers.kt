package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.crypto.AesKey
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.Hasher
import io.github.yuroyami.archivekodec.crypto.constantTimeEquals
import io.github.yuroyami.archivekodec.crypto.utf8
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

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

    /** Encrypt the next [length] payload bytes in place, after [encrypt] wrote the header. */
    internal fun encryptInPlace(data: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) data[i] = encryptByte(data[i].toInt() and 0xFF).toByte()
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
    private const val VERIFIER_SIZE = 2

    const val TAG_SIZE: Int = 10

    fun keyBytes(strength: Int): Int = when (strength) {
        1 -> 16
        2 -> 24
        3 -> 32
        else -> throw ArchiveUnsupportedException("ZIP: unknown WinZip AES strength $strength")
    }

    fun saltLength(strength: Int): Int = keyBytes(strength) / 2

    /** The bytes before the ciphertext: the salt and the password verifier. */
    fun headSize(strength: Int): Int = saltLength(strength) + VERIFIER_SIZE

    fun overhead(strength: Int): Int = headSize(strength) + TAG_SIZE

    /** The two keys of one member: AES in counter mode, and the HMAC-SHA1 over its ciphertext. */
    class Keys(private val aes: AesKey, private val mac: Hasher, val head: ByteArray) : AutoCloseable {
        /** Feed ciphertext to the authentication code. */
        fun authenticate(data: ByteArray, offset: Int, length: Int) = mac.update(data, offset, length)

        /**
         * XOR `data[offset, offset + length)` with the keystream from byte [position] of the member on.
         * [position] and every piece but the last are whole blocks.
         */
        fun crypt(data: ByteArray, offset: Int, length: Int, position: Long) = aes.xorCounter(data, offset, length, 1 + position / 16)

        /** The tag over what [authenticate] was given. The next call starts a new one. */
        fun tag(): ByteArray = mac.finish().copyOf(TAG_SIZE)

        /** Compare [tag], at [offset] in [data], with the ciphertext given. */
        fun check(data: ByteArray, offset: Int = 0) {
            if (!constantTimeEquals(tag(), 0, data, offset, TAG_SIZE)) {
                throw ArchiveAuthenticationException("ZIP: WinZip AES authentication code does not match; the data was altered")
            }
        }

        override fun close() {
            try { aes.close() } finally { mac.close() }
        }
    }

    /** The keys for the member whose data starts with [head], its salt and verifier. */
    fun open(crypto: CryptoProvider, password: CharArray, strength: Int, head: ByteArray): Keys {
        val saltLength = saltLength(strength)
        val keys = derive(crypto, password, strength, head.copyOf(saltLength))
        if (!constantTimeEquals(keys.head, saltLength, head, saltLength, VERIFIER_SIZE)) {
            keys.close()
            throw ArchivePasswordException("ZIP: wrong password")
        }
        return keys
    }

    /** Keys for a new member, under a fresh salt. [Keys.head] goes before its ciphertext. */
    fun create(crypto: CryptoProvider, password: CharArray, strength: Int): Keys {
        val salt = crypto.randomBytes(saltLength(strength))
        check(salt.size == saltLength(strength)) { "crypto provider returned ${salt.size} random bytes, not ${saltLength(strength)}" }
        return derive(crypto, password, strength, salt)
    }

    /** PBKDF2 gives the AES key, the HMAC key and the verifier, in that order. */
    private fun derive(crypto: CryptoProvider, password: CharArray, strength: Int, salt: ByteArray): Keys {
        val keyLength = keyBytes(strength)
        val size = 2 * keyLength + VERIFIER_SIZE
        val utf8 = password.utf8()
        val material = try { crypto.pbkdf2(CryptoHash.SHA1, utf8, salt, ITERATIONS, size) } finally { utf8.fill(0) }
        check(material.size == size) { "crypto provider returned ${material.size} PBKDF2 bytes, not $size" }
        val aesKey = material.copyOf(keyLength)
        val macKey = material.copyOfRange(keyLength, 2 * keyLength)
        try {
            return Keys(crypto.aes(aesKey), crypto.hmac(CryptoHash.SHA1, macKey), salt + material.copyOfRange(2 * keyLength, size))
        } finally {
            for (secret in arrayOf(material, aesKey, macKey)) secret.fill(0)
        }
    }

    /**
     * Check the password and the authentication code, then decrypt. Nothing is decrypted, let
     * alone decompressed, unless the HMAC over the ciphertext matches.
     */
    fun decrypt(crypto: CryptoProvider, password: CharArray, strength: Int, data: ByteArray): ByteArray {
        val head = headSize(strength)
        if (data.size < head + TAG_SIZE) throw ArchiveFormatException("ZIP: WinZip AES data is shorter than its salt and tag")
        return open(crypto, password, strength, data.copyOf(head)).use { keys ->
            val cipher = data.copyOfRange(head, data.size - TAG_SIZE)
            keys.authenticate(cipher, 0, cipher.size)
            keys.check(data, data.size - TAG_SIZE)
            keys.crypt(cipher, 0, cipher.size, 0)
            cipher
        }
    }
}

/**
 * Encrypts one member's compressed bytes on their way to [out], as [encryption] says: the salt and
 * verifier (or ZipCrypto's header, whose last byte is [check]) first, then the data as it is
 * written, and WinZip AES's tag in [finish].
 */
internal class MemberCipher(encryption: ZipEncryption, check: Int, private val out: ByteSink) : ByteSink, AutoCloseable {
    private val aes: WinZipAes.Keys? =
        if (encryption.zipCrypto) null else encryption.withPassword { WinZipAes.create(encryption.crypto, it, encryption.strength) }
    private val legacy: ZipCrypto? = if (!encryption.zipCrypto) null else encryption.withPassword { password ->
        val key = password.utf8()
        try { ZipCrypto(key) } finally { key.fill(0) }
    }
    private val buffer = ByteArray(PIECE)
    private var used = 0
    private var position = 0L

    init {
        val head = aes?.head ?: legacy!!.encrypt(ByteArray(0), encryption.crypto.randomBytes(11), check)
        out.write(head, 0, head.size)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            val n = minOf(end - at, PIECE - used)
            bytes.copyInto(buffer, used, at, at + n)
            used += n
            at += n
            if (used == PIECE) flush()
        }
    }

    private fun flush() {
        if (used == 0) return
        if (aes != null) {
            aes.crypt(buffer, 0, used, position)
            aes.authenticate(buffer, 0, used)
        } else legacy!!.encryptInPlace(buffer, 0, used)
        out.write(buffer, 0, used)
        position += used
        used = 0
    }

    /** Write what is left and the tag. */
    fun finish() {
        flush()
        aes?.tag()?.let { out.write(it, 0, it.size) }
    }

    override fun close() {
        aes?.close()
    }

    private companion object {
        /** Whole AES blocks, as counter mode in pieces needs. */
        const val PIECE = 64 * 1024
    }
}

/** [plain] encrypted whole; [check] as in [MemberCipher]. */
internal fun ZipEncryption.encrypt(plain: ByteArray, check: Int): ByteArray {
    val out = ByteArrayBuilder(plain.size + 64)
    MemberCipher(this, check) { b, o, n -> out.append(b, o, n) }.use { cipher ->
        cipher.write(plain, 0, plain.size)
        cipher.finish()
    }
    return out.takeByteArray()
}
