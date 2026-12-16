package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.crypto.CryptoProvider

/**
 * 7z AES-256-CBC (coder 06 F1 07 01). The key is SHA-256 over 2^cycles rounds of salt,
 * UTF-16LE password and a 64-bit round counter; the properties carry the cycle count,
 * salt and IV. 7z adds no authentication: a wrong password shows up as undecodable data.
 */
internal object SevenZipAes {
    /** 7-Zip writes 19; each step doubles the work, so a hostile header cannot ask for more than this. */
    private const val MAX_CYCLES_POWER = 24

    fun decrypt(crypto: CryptoProvider, password: CharArray, properties: ByteArray, data: ByteArray, cache: KeyCache): ByteArray {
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
        if (data.size % 16 != 0) throw ArchiveFormatException("7z: AES data is not a whole number of blocks")
        val key = cache.get(password, salt, power)
        try {
            return crypto.aesCbcDecrypt(key, iv, data)
        } finally {
            key.fill(0)
        }
    }

    /** The key for [password], [salt] and 2^[power] rounds; a [power] of 0x3F means no hashing. */
    fun deriveKey(password: CharArray, salt: ByteArray, power: Int): ByteArray {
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
    class KeyCache {
        private var password: CharArray? = null
        private var salt: ByteArray? = null
        private var power = -1
        private var key: ByteArray? = null

        /** A copy of the key for these inputs, derived only when they differ from the last call. */
        fun get(password: CharArray, salt: ByteArray, power: Int): ByteArray {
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
        fun clear() {
            password?.fill('\u0000')
            key?.fill(0)
            password = null
            salt = null
            key = null
            power = -1
        }
    }
}
