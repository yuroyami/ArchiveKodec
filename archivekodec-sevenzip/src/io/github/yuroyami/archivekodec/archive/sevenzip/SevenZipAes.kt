package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * 7z AES-256-CBC (coder 06 F1 07 01). The key is SHA-256 over 2^cycles rounds of salt,
 * UTF-16LE password and a 64-bit round counter; the properties carry the cycle count,
 * salt and IV. 7z adds no authentication: a wrong password shows up as undecodable data.
 */
@InternalArchiveKodecApi public object SevenZipAes {
    /** 7-Zip writes 19; each step doubles the work, so a hostile header cannot ask for more than this. */
    private const val MAX_CYCLES_POWER = 24

    public fun decrypt(crypto: CryptoProvider, password: CharArray, properties: ByteArray, data: ByteArray, cache: KeyCache): ByteArray {
        if (data.size % 16 != 0) throw ArchiveFormatException("7z: AES data is not a whole number of blocks")
        val (key, iv) = keyAndIv(password, properties, cache)
        try {
            return crypto.aesCbcDecrypt(key, iv, data)
        } finally {
            key.fill(0)
        }
    }

    /**
     * Ciphertext of [length] bytes read from [input], decrypted a piece at a time: each piece is
     * whole blocks, and its last ciphertext block is the next piece's IV. [close] wipes the key.
     */
    public class Decrypting(
        private val crypto: CryptoProvider, private val key: ByteArray, private var iv: ByteArray,
        private val input: ByteSource, private val length: Long,
    ) : ByteSource {
        private val cipher = ByteArray(minOf(length, PIECE.toLong()).toInt())
        private var plain = ByteArray(0)
        private var at = 0
        private var done = 0L

        init {
            if (length % 16 != 0L) throw ArchiveFormatException("7z: AES data is not a whole number of blocks")
        }

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (at == plain.size) {
                if (done == this.length) return -1
                val n = minOf(cipher.size.toLong(), this.length - done).toInt()
                var got = 0
                while (got < n) {
                    val r = input.read(cipher, got, n - got)
                    if (r <= 0) throw ArchiveFormatException("7z: AES data ends early")
                    got += r
                }
                val piece = if (n == cipher.size) cipher else cipher.copyOf(n)
                plain = crypto.aesCbcDecrypt(key, iv, piece)
                if (plain.size != n) throw IllegalStateException("crypto provider returned ${plain.size} bytes for $n")
                iv = piece.copyOfRange(n - 16, n)
                done += n
                at = 0
            }
            val n = minOf(length, plain.size - at)
            plain.copyInto(into, offset, at, at + n)
            at += n
            return n
        }

        public fun close() {
            key.fill(0)
            plain.fill(0)
        }
    }

    private const val PIECE = 1 shl 16

    /**
     * The coder properties 7-Zip reads for 2^[power] rounds, [salt] (0 to 16 bytes) and the
     * 16-byte [iv]: the power with the salt and IV flags, their sizes less one, then both.
     */
    public fun properties(power: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        require(power in 0..0x3F) { "7z: AES power $power is out of range" }
        require(salt.size <= 16 && iv.size in 1..16) { "7z: AES salt or IV size out of range" }
        val out = ByteArray(2 + salt.size + iv.size)
        out[0] = (power or (if (salt.isEmpty()) 0 else 0x80) or 0x40).toByte()
        // A salt or IV of n bytes is the flag (one byte) plus n - 1 in the nibble; 16 is the flag and 15.
        out[1] = (((if (salt.isEmpty()) 0 else salt.size - 1) shl 4) or (iv.size - 1)).toByte()
        salt.copyInto(out, 2)
        iv.copyInto(out, 2 + salt.size)
        return out
    }

    /**
     * A sink that AES-256-CBC encrypts what it is given under [key] and [iv] and writes the
     * ciphertext to [out], a piece of whole blocks at a time; [finish] pads the last block with
     * zeros, as 7-Zip does (the coder's unpacked size drops them), and wipes the key.
     */
    public class Encrypting(
        private val crypto: CryptoProvider, private val key: ByteArray, iv: ByteArray, private val out: ByteSink,
    ) : ByteSink {
        private var iv = iv.copyOf()
        private val buffer = ByteArray(PIECE)
        private var filled = 0
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the AES stream is finished" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, buffer.size - filled)
                bytes.copyInto(buffer, filled, at, at + n)
                filled += n
                at += n
                if (filled == buffer.size) emit(buffer.size)
            }
        }

        private fun emit(size: Int) {
            val cipher = crypto.aesCbcEncrypt(key, iv, if (size == buffer.size) buffer else buffer.copyOf(size))
            if (cipher.size != size) throw IllegalStateException("crypto provider returned ${cipher.size} bytes for $size")
            cipher.copyInto(iv, 0, size - 16, size)
            out.write(cipher, 0, size)
            filled = 0
        }

        /** Pad and encrypt the last block, and wipe the key and the plaintext held. */
        public fun finish() {
            if (finished) return
            finished = true
            try {
                if (filled % 16 != 0) {
                    val padded = (filled + 15) / 16 * 16
                    buffer.fill(0, filled, padded)
                    filled = padded
                }
                if (filled > 0) emit(filled)
            } finally {
                key.fill(0)
                buffer.fill(0)
            }
        }
    }

    /** The key and IV that [properties] name for [password]. The caller wipes the key. */
    public fun keyAndIv(password: CharArray, properties: ByteArray, cache: KeyCache): Pair<ByteArray, ByteArray> {
        if (properties.isEmpty()) throw ArchiveFormatException("7z: missing AES properties")
        val b0 = properties[0].toInt() and 0xFF
        val power = b0 and 0x3F
        var salt = ByteArray(0)
        val iv = ByteArray(16)
        if (b0 and 0xC0 != 0) {
            if (properties.size < 2) throw ArchiveFormatException("7z: truncated AES properties")
            val b1 = properties[1].toInt() and 0xFF
            val saltSize = ((b0 ushr 7) and 1) + (b1 ushr 4)
            val ivSize = ((b0 ushr 6) and 1) + (b1 and 0x0F)
            if (properties.size < 2 + saltSize + ivSize || ivSize > 16) throw ArchiveFormatException("7z: invalid AES properties")
            salt = properties.copyOfRange(2, 2 + saltSize)
            properties.copyInto(iv, 0, 2 + saltSize, 2 + saltSize + ivSize)
        }
        if (power != 0x3F && power > MAX_CYCLES_POWER) {
            throw ArchiveUnsupportedException("7z: AES key derivation with 2^$power rounds is above the supported 2^$MAX_CYCLES_POWER")
        }
        return cache.get(password, salt, power) to iv
    }

    /** The key for [password], [salt] and 2^[power] rounds; a [power] of 0x3F means no hashing. */
    public fun deriveKey(password: CharArray, salt: ByteArray, power: Int): ByteArray {
        require(power == 0x3F || power in 0..MAX_CYCLES_POWER) { "7z: AES key derivation power $power is out of range" }
        val utf16 = ByteArray(password.size * 2)
        for (i in password.indices) {
            utf16[2 * i] = password[i].code.toByte()
            utf16[2 * i + 1] = (password[i].code ushr 8).toByte()
        }
        val unit = salt.size + utf16.size + 8
        if (power == 0x3F) {
            val key = ByteArray(32)
            salt.copyInto(key, 0, 0, minOf(32, salt.size))
            if (salt.size < 32) utf16.copyInto(key, salt.size, 0, minOf(32 - salt.size, utf16.size))
            utf16.fill(0)
            return key
        }
        // Each round hashes salt, password and an 8-byte counter. A batch of rounds goes to SHA-256 in one call.
        val rounds = 1 shl power
        val slots = minOf(rounds, maxOf(1, 4096 / unit))
        val batch = ByteArray(slots * unit)
        for (k in 0 until slots) {
            salt.copyInto(batch, k * unit)
            utf16.copyInto(batch, k * unit + salt.size)
        }
        utf16.fill(0)
        try {
            val sha = Sha256()
            var r = 0
            while (r < rounds) {
                val n = minOf(slots, rounds - r)
                // At most 2^24 rounds, so the counter fits in its low 4 bytes and the upper 4 stay zero.
                for (k in 0 until n) {
                    val at = k * unit + unit - 8
                    val counter = r + k
                    batch[at] = counter.toByte()
                    batch[at + 1] = (counter ushr 8).toByte()
                    batch[at + 2] = (counter ushr 16).toByte()
                    batch[at + 3] = (counter ushr 24).toByte()
                }
                sha.update(batch, 0, n * unit)
                r += n
            }
            return sha.digest()
        } finally {
            batch.fill(0)
        }
    }

    /**
     * The last derived key. Every folder of a 7z archive, and its encrypted header, usually
     * shares one password and salt, so the costly derivation runs once per reader. Not thread-safe.
     */
    public class KeyCache {
        private var password: CharArray? = null
        private var salt: ByteArray? = null
        private var power = -1
        private var key: ByteArray? = null

        /** A copy of the key for these inputs, derived only when they differ from the last call. */
        public fun get(password: CharArray, salt: ByteArray, power: Int): ByteArray {
            val cached = key
            if (cached != null && power == this.power && salt.contentEquals(this.salt) && password.contentEquals(this.password)) {
                return cached.copyOf()
            }
            clear()
            val derived = deriveKey(password, salt, power)
            this.password = password.copyOf()
            this.salt = salt.copyOf()
            this.power = power
            key = derived.copyOf()
            return derived
        }

        /** Wipe the remembered password and key. */
        public fun clear() {
            password?.fill('\u0000')
            key?.fill(0)
            password = null
            salt = null
            key = null
            power = -1
        }
    }
}
