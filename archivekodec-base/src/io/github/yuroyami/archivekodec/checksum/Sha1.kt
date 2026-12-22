package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** SHA-1 (FIPS 180-4), for WIM's resource hashes and for HMAC-SHA1 in WinZip AES. */
@ArchiveKodecSpi public class Sha1 : BlockHash(INITIAL, 20, 80) {
    override fun compress() {
        for (t in 16 until 80) w[t] = (w[t - 3] xor w[t - 8] xor w[t - 14] xor w[t - 16]).rotateLeft(1)
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        // Four groups of 20 rounds, each with its own function and constant.
        for (t in 0 until 20) {
            val temp = a.rotateLeft(5) + ((b and c) or (b.inv() and d)) + e + 0x5A827999 + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = temp
        }
        for (t in 20 until 40) {
            val temp = a.rotateLeft(5) + (b xor c xor d) + e + 0x6ED9EBA1 + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = temp
        }
        for (t in 40 until 60) {
            val temp = a.rotateLeft(5) + ((b and c) or (b and d) or (c and d)) + e + 0x8F1BBCDC.toInt() + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = temp
        }
        for (t in 60 until 80) {
            val temp = a.rotateLeft(5) + (b xor c xor d) + e + 0xCA62C1D6.toInt() + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = temp
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
    }

    public companion object {
        private val INITIAL = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())

        public fun of(data: ByteArray): ByteArray = Sha1().apply { update(data) }.digest()
    }
}
