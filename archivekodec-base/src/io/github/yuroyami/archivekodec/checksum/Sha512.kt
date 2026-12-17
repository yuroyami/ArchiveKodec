package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * SHA-512 (FIPS 180-4), or SHA-384 when [bits] is 384 (its own initial values, the digest cut to
 * 48 bytes), for the XAR checksum styles and RPM file digests that name them.
 */
@InternalArchiveKodecApi public class Sha512(private val bits: Int = 512) {
    init {
        require(bits == 512 || bits == 384) { "SHA-2 with 64-bit words is SHA-512 or SHA-384 here, not $bits bits" }
    }

    private val h = if (bits == 512) INITIAL_512.copyOf() else INITIAL_384.copyOf()
    private val block = ByteArray(128)
    private var blockSize = 0
    private var total = 0L
    private val w = LongArray(80)

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        var i = offset
        val end = offset + length
        total += length
        if (blockSize > 0) {
            val n = minOf(128 - blockSize, end - i)
            data.copyInto(block, blockSize, i, i + n)
            blockSize += n
            i += n
            if (blockSize < 128) return
            compress(block, 0)
            blockSize = 0
        }
        while (end - i >= 128) {
            compress(data, i)
            i += 128
        }
        data.copyInto(block, 0, i, end)
        blockSize = end - i
    }

    public fun digest(): ByteArray {
        val bits = total * 8
        update(byteArrayOf(0x80.toByte()))
        while (blockSize != 112) update(byteArrayOf(0))
        // A 128-bit length, whose upper half is zero for any input a Long counts.
        val length = ByteArray(16) { if (it < 8) 0 else (bits ushr (120 - 8 * it)).toByte() }
        update(length)
        return ByteArray(this.bits / 8) { (h[it / 8] ushr (56 - 8 * (it % 8))).toByte() }
    }

    private fun compress(source: ByteArray, at: Int) {
        for (t in 0 until 16) {
            var v = 0L
            for (k in 0 until 8) v = (v shl 8) or (source[at + 8 * t + k].toLong() and 0xFF)
            w[t] = v
        }
        for (t in 16 until 80) {
            val s0 = w[t - 15].rotateRight(1) xor w[t - 15].rotateRight(8) xor (w[t - 15] ushr 7)
            val s1 = w[t - 2].rotateRight(19) xor w[t - 2].rotateRight(61) xor (w[t - 2] ushr 6)
            w[t] = w[t - 16] + s0 + w[t - 7] + s1
        }
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
        var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
        for (t in 0 until 80) {
            val t1 = hh + (e.rotateRight(14) xor e.rotateRight(18) xor e.rotateRight(41)) + ((e and f) xor (e.inv() and g)) + K[t] + w[t]
            val t2 = (a.rotateRight(28) xor a.rotateRight(34) xor a.rotateRight(39)) + ((a and b) xor (a and c) xor (b and c))
            hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh
    }

    private companion object {
        val INITIAL_512 = longArrayOf(
            0x6a09e667f3bcc908, -0x4498517a7b3558c5, 0x3c6ef372fe94f82b, -0x5ab00ac5a0e2c90f,
            0x510e527fade682d1, -0x64fa9773d4c193e1, 0x1f83d9abfb41bd6b, 0x5be0cd19137e2179,
        )
        val INITIAL_384 = longArrayOf(
            -0x344462a23efa6128, 0x629a292a367cd507, -0x6ea6fea5cf8f22e9, 0x152fecd8f70e5939,
            0x67332667ffc00b31, -0x714bb57897a7eaef, -0x24f3d1f29b067059, 0x47b5481dbefa4fa4,
        )
        val K = longArrayOf(
            0x428a2f98d728ae22, 0x7137449123ef65cd, -0x4a3f043013b2c4d1, -0x164a245a7e762444,
            0x3956c25bf348b538, 0x59f111f1b605d019, -0x6dc07d5b50e6b065, -0x54e3a12a25927ee8,
            -0x27f855675cfcfdbe, 0x12835b0145706fbe, 0x243185be4ee4b28c, 0x550c7dc3d5ffb4e2,
            0x72be5d74f27b896f, -0x7f214e01c4e9694f, -0x6423f958da38edcb, -0x3e640e8b3096d96c,
            -0x1b64963e610eb52e, -0x1041b879c7b0da1d, 0x0fc19dc68b8cd5b5, 0x240ca1cc77ac9c65,
            0x2de92c6f592b0275, 0x4a7484aa6ea6e483, 0x5cb0a9dcbd41fbd4, 0x76f988da831153b5,
            -0x67c1aead11992055, -0x57ce3992d24bcdf0, -0x4ffcd8376704dec1, -0x40a680384110f11c,
            -0x391ff40cc257703e, -0x2a586eb86cf558db, 0x06ca6351e003826f, 0x142929670a0e6e70,
            0x27b70a8546d22ffc, 0x2e1b21385c26c926, 0x4d2c6dfc5ac42aed, 0x53380d139d95b3df,
            0x650a73548baf63de, 0x766a0abb3c77b2a8, -0x7e3d36d1b812511a, -0x6d8dd37aeb7dcac5,
            -0x5d40175eb30efc9c, -0x57e599b443bdcfff, -0x3db4748f2f07686f, -0x3893ae5cf9ab41d0,
            -0x2e6d17e62910ade8, -0x2966f9dbaa9a56f0, -0x0bf1ca7aa88edfd6, 0x106aa07032bbd1b8,
            0x19a4c116b8d2d0c8, 0x1e376c085141ab53, 0x2748774cdf8eeb99, 0x34b0bcb5e19b48a8,
            0x391c0cb3c5c95a63, 0x4ed8aa4ae3418acb, 0x5b9cca4f7763e373, 0x682e6ff3d6b2b8a3,
            0x748f82ee5defb2fc, 0x78a5636f43172f60, -0x7b3787eb5e0f548e, -0x7338fdf7e59bc614,
            -0x6f410005dc9ce1d8, -0x5baf9314217d4217, -0x41065c084d3986eb, -0x398e870d1c8dacd5,
            -0x35d8c13115d99e64, -0x2e794738de3f3df9, -0x15258229321f14e2, -0x0a82b08011912e88,
            0x06f067aa72176fba, 0x0a637dc5a2c898a6, 0x113f9804bef90dae, 0x1b710b35131c471b,
            0x28db77f523047d84, 0x32caab7b40c72493, 0x3c9ebe0a15c9bebc, 0x431d67c49c100d4c,
            0x4cc5d4becb3e42b6, 0x597f299cfc657e2a, 0x5fcb6fab3ad6faec, 0x6c44198c4a475817,
        )
    }
}
