package io.github.yuroyami.archivekodec.archive.rar

import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.crypto.CryptoProvider

/**
 * RAR 3.x and 4.x encryption (the "RAR4" container, unpack versions 29 and 36): AES-128-CBC with
 * a key and IV from 2^18 rounds of SHA-1 over the UTF-16LE password, an 8-byte salt and a round
 * counter.
 *
 * Ported from XADMaster's `XADRARAESHandle.m` (`keyForPassword:salt:brokenHash:`) and `RARBug.c`
 * (commit 7cb9ee0), with the permission of their copyright holders; see
 * reference/REFERENCES.md. Archives whose main header names an encryption version below 36
 * were written by a RAR whose SHA-1 wrote its expanded message schedule back into the hashed
 * buffer ([brokenHash]); the derivation repeats that, as RAR must to read them.
 */
internal object Rar4Crypto {
    /** The 16-byte IV followed by the 16-byte AES key. */
    fun keyAndIv(password: CharArray, salt: ByteArray?, brokenHash: Boolean): ByteArray {
        val length = minOf(password.size, 126)
        val buffer = ByteArray(length * 2 + (salt?.size ?: 0))
        for (i in 0 until length) {
            buffer[2 * i] = password[i].code.toByte()
            buffer[2 * i + 1] = (password[i].code ushr 8).toByte()
        }
        salt?.copyInto(buffer, length * 2)
        val result = ByteArray(32)
        val sha = RarSha1()
        val counter = ByteArray(3)
        for (i in 0 until ROUNDS) {
            sha.update(buffer, buffer.size, brokenHash)
            counter[0] = i.toByte(); counter[1] = (i ushr 8).toByte(); counter[2] = (i ushr 16).toByte()
            sha.update(counter, 3, brokenHash)
            if (i % (ROUNDS / 16) == 0) result[i / (ROUNDS / 16)] = sha.copy().digest()[19]
        }
        val digest = sha.digest()
        for (i in 0 until 16) result[16 + i] = digest[i xor 3]
        buffer.fill(0)
        return result
    }

    private const val ROUNDS = 0x40000
}

/**
 * SHA-1 that can repeat RAR 3.x's flaw: when [update] hashes whole 64-byte blocks straight from
 * the caller's buffer, that RAR overwrote each block with the last sixteen words of its message
 * schedule, little-endian, so the next round hashed changed data.
 */
internal class RarSha1 private constructor(
    private val h: IntArray, private val block: ByteArray, private var blockSize: Int, private var total: Long,
) {
    constructor() : this(intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt()), ByteArray(64), 0, 0L)

    private val w = IntArray(80)

    fun copy(): RarSha1 = RarSha1(h.copyOf(), block.copyOf(), blockSize, total)

    /** Hash [length] bytes of [data] from its start, garbling them as RAR 3.x did when [bug] is set. */
    fun update(data: ByteArray, length: Int, bug: Boolean) {
        // As RAR 3.x: the bytes that complete the pending block are hashed as they are; only the
        // whole blocks after them are hashed in place and garbled.
        val first = 64 - blockSize
        if (!bug || length <= first) {
            plain(data, 0, length)
            return
        }
        plain(data, 0, first)
        var i = first
        while (length - i >= 64) {
            compress(data, i)
            total += 64
            for (k in 0 until 64) data[i + k] = (w[64 + k / 4] ushr ((k % 4) * 8)).toByte()
            i += 64
        }
        plain(data, i, length - i)
    }

    private fun plain(data: ByteArray, offset: Int, length: Int) {
        var i = offset
        val end = offset + length
        total += length
        if (blockSize > 0) {
            val n = minOf(64 - blockSize, end - i)
            data.copyInto(block, blockSize, i, i + n)
            blockSize += n
            i += n
            if (blockSize < 64) return
            compress(block, 0)
            blockSize = 0
        }
        while (end - i >= 64) {
            compress(data, i)
            i += 64
        }
        data.copyInto(block, 0, i, end)
        blockSize = end - i
    }

    fun digest(): ByteArray {
        val bits = total * 8
        val pad = ByteArray(if (blockSize < 56) 56 - blockSize else 120 - blockSize)
        pad[0] = 0x80.toByte()
        plain(pad, 0, pad.size)
        plain(ByteArray(8) { (bits ushr (56 - 8 * it)).toByte() }, 0, 8)
        return ByteArray(20) { (h[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
    }

    private fun compress(source: ByteArray, at: Int) {
        for (t in 0 until 16) {
            val o = at + 4 * t
            w[t] = (source[o].toInt() and 0xFF shl 24) or (source[o + 1].toInt() and 0xFF shl 16) or
                (source[o + 2].toInt() and 0xFF shl 8) or (source[o + 3].toInt() and 0xFF)
        }
        for (t in 16 until 80) w[t] = (w[t - 3] xor w[t - 8] xor w[t - 14] xor w[t - 16]).rotateLeft(1)
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]; var e = h[4]
        for (t in 0 until 80) {
            val f = when {
                t < 20 -> ((b and c) or (b.inv() and d)) + 0x5A827999
                t < 40 -> (b xor c xor d) + 0x6ED9EBA1
                t < 60 -> ((b and c) or (b and d) or (c and d)) + 0x8F1BBCDC.toInt()
                else -> (b xor c xor d) + 0xCA62C1D6.toInt()
            }
            val temp = a.rotateLeft(5) + f + e + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = temp
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e
    }
}

/**
 * RAR 5.0 encryption, from RARLAB's technote: AES-256-CBC with a key from PBKDF2-HMAC-SHA256 of
 * the UTF-8 password and a 16-byte salt, 2^count iterations. The technote says the password
 * check value comes from additional PBKDF2 rounds and leaves the rest to UnRAR's source, which
 * is not read here. The rest was found by testing against archives RAR wrote, with
 * [Rar5Crypto] computing the PBKDF2 chain past the key: the value after 16 more rounds keys the
 * HMAC-SHA256 that tweaks checksums, and the value after 32 more rounds, its 32 bytes folded by
 * XOR into 8, is the check value, followed by the first 4 bytes of its SHA-256.
 */
internal class Rar5Crypto private constructor(val key: ByteArray, val hashKey: ByteArray, val check: ByteArray) {
    /** Whether [stored], a header's 12-byte check value or its first 8 bytes, matches this password. */
    fun matches(stored: ByteArray): Boolean = stored.size >= 8 && stored.copyOf(8).contentEquals(check)

    /** RAR's tweaked CRC-32 of data whose plain CRC-32 is [crc]: it depends on the key. */
    fun tweakCrc(crc: Long): Long {
        val mac = hmacSha256(hashKey, ByteArray(4) { (crc ushr (8 * it)).toByte() })
        var result = 0L
        for (i in mac.indices) result = result xor ((mac[i].toLong() and 0xFF) shl (8 * (i and 3)))
        return result
    }

    /** RAR's tweaked BLAKE2sp digest of data whose plain digest is [digest]: its HMAC-SHA256 under the hash key. */
    fun tweakHash(digest: ByteArray): ByteArray = hmacSha256(hashKey, digest)

    fun clear() {
        key.fill(0); hashKey.fill(0)
    }

    companion object {
        /** The highest iteration logarithm accepted: 2^24 rounds, RAR's own ceiling. */
        const val MAX_COUNT = 24

        fun derive(password: CharArray, salt: ByteArray, count: Int): Rar5Crypto {
            val utf8 = password.concatToString().encodeToByteArray()
            try {
                val iterations = 1 shl count
                val ipad = ByteArray(64)
                val opad = ByteArray(64)
                val keyBlock = if (utf8.size > 64) Sha256().apply { update(utf8) }.digest() else utf8
                for (i in 0 until 64) {
                    val k = if (i < keyBlock.size) keyBlock[i].toInt() else 0
                    ipad[i] = (k xor 0x36).toByte()
                    opad[i] = (k xor 0x5C).toByte()
                }
                fun mac(data: ByteArray): ByteArray {
                    val inner = Sha256().apply { update(ipad); update(data) }.digest()
                    return Sha256().apply { update(opad); update(inner) }.digest()
                }
                var u = mac(salt + byteArrayOf(0, 0, 0, 1))
                val t = u.copyOf()
                var key: ByteArray? = null
                var hashKey: ByteArray? = null
                for (round in 2..iterations + 32) {
                    u = mac(u)
                    for (i in 0 until 32) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                    when (round) {
                        iterations -> key = t.copyOf()
                        iterations + 16 -> hashKey = t.copyOf()
                    }
                }
                if (iterations == 1) key = mac(salt + byteArrayOf(0, 0, 0, 1))
                val check = ByteArray(8)
                for (i in 0 until 32) check[i % 8] = (check[i % 8].toInt() xor t[i].toInt()).toByte()
                ipad.fill(0); opad.fill(0)
                return Rar5Crypto(key!!, hashKey!!, check)
            } finally {
                utf8.fill(0)
            }
        }

        /** Whether [stored]'s last 4 bytes are the SHA-256 of its first 8, so damage is told from a wrong password. */
        fun checkIsIntact(stored: ByteArray): Boolean {
            if (stored.size < 12) return false
            val sum = Sha256().apply { update(stored, 0, 8) }.digest()
            for (i in 0 until 4) if (sum[i] != stored[8 + i]) return false
            return true
        }

        fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val block = if (key.size > 64) Sha256().apply { update(key) }.digest() else key
            val ipad = ByteArray(64) { ((if (it < block.size) block[it].toInt() else 0) xor 0x36).toByte() }
            val opad = ByteArray(64) { ((if (it < block.size) block[it].toInt() else 0) xor 0x5C).toByte() }
            val inner = Sha256().apply { update(ipad); update(data) }.digest()
            return Sha256().apply { update(opad); update(inner) }.digest()
        }
    }
}

/**
 * AES-CBC decryption of a stream that arrives in pieces of any size: whole blocks are decrypted
 * as they arrive, each piece chaining from the last ciphertext block of the one before. Bytes
 * past the last whole block are dropped.
 */
internal class CbcPieces(
    private val crypto: CryptoProvider,
    private val key: ByteArray,
    iv: ByteArray,
    private val raw: () -> ByteArray?,
) {
    private var chain = iv.copyOf()
    private var pending = ByteArray(0)

    /** The next decrypted piece, or null at the end. */
    fun next(): ByteArray? {
        while (true) {
            val piece = raw() ?: return null
            val joined = if (pending.isEmpty()) piece else pending + piece
            val whole = joined.size and 15.inv()
            if (whole == 0) {
                pending = joined
                continue
            }
            val cipher = if (whole == joined.size) joined else joined.copyOf(whole)
            pending = joined.copyOfRange(whole, joined.size)
            val plain = crypto.aesCbcDecrypt(key, chain, cipher)
            if (plain.size != whole) throw IllegalStateException("crypto provider returned ${plain.size} bytes for $whole")
            chain = cipher.copyOfRange(whole - 16, whole)
            return plain
        }
    }
}
