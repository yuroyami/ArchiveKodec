package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.checksum.Sha512

/** A running digest of one of the algorithms an RPM header names for its file digests. */
internal interface RpmDigest {
    fun update(data: ByteArray, offset: Int, length: Int)
    fun digest(): ByteArray

    companion object {
        /**
         * The digest for an RPM `FILEDIGESTALGO` value (PGP hash numbers: 1 MD5, 2 SHA-1, 8
         * SHA-256, 9 SHA-384, 10 SHA-512, 11 SHA-224), or null when this reader cannot compute it
         * (the SHA-3 numbers 12 and 14, and the obsolete RIPEMD-160, MD2, TIGER and HAVAL, none of
         * which rpmbuild offers for file digests), in which case file digests go unchecked.
         */
        fun of(algorithm: Int): RpmDigest? = when (algorithm) {
            1 -> Md5()
            2 -> object : RpmDigest {
                private val sha = Sha1()
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            8, 11 -> object : RpmDigest {
                private val sha = Sha256(if (algorithm == 11) 224 else 256)
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            9, 10 -> object : RpmDigest {
                private val sha = Sha512(if (algorithm == 9) 384 else 512)
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            else -> null
        }
    }
}

/** MD5 (RFC 1321), written from the RFC's description, as the XAR reader's is: RPM file digests made before rpm 4.6 use it. */
internal class Md5 : RpmDigest {
    private val h = intArrayOf(0x67452301, -0x10325477, -0x67452302, 0x10325476)
    private val block = ByteArray(64)
    private var filled = 0
    private var total = 0L
    private val x = IntArray(16)

    override fun update(data: ByteArray, offset: Int, length: Int) {
        var i = offset
        val end = offset + length
        total += length
        while (i < end) {
            val n = minOf(64 - filled, end - i)
            data.copyInto(block, filled, i, i + n)
            filled += n
            i += n
            if (filled == 64) {
                compress()
                filled = 0
            }
        }
    }

    override fun digest(): ByteArray {
        val bits = total * 8
        val pad = ByteArray(if (filled < 56) 56 - filled else 120 - filled)
        pad[0] = 0x80.toByte()
        val saved = total
        update(pad, 0, pad.size)
        val len = ByteArray(8) { (bits ushr (8 * it)).toByte() }
        update(len, 0, 8)
        total = saved
        return ByteArray(16) { (h[it / 4] ushr (8 * (it % 4))).toByte() }
    }

    private fun compress() {
        for (i in 0 until 16) {
            x[i] = (block[4 * i].toInt() and 0xFF) or ((block[4 * i + 1].toInt() and 0xFF) shl 8) or
                ((block[4 * i + 2].toInt() and 0xFF) shl 16) or ((block[4 * i + 3].toInt() and 0xFF) shl 24)
        }
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        for (i in 0 until 64) {
            val f: Int
            val g: Int
            when (i shr 4) {
                0 -> { f = (b and c) or (b.inv() and d); g = i }
                1 -> { f = (d and b) or (d.inv() and c); g = (5 * i + 1) and 15 }
                2 -> { f = b xor c xor d; g = (3 * i + 5) and 15 }
                else -> { f = c xor (b or d.inv()); g = (7 * i) and 15 }
            }
            val t = d
            d = c
            c = b
            b += (a + f + K[i] + x[g]).rotateLeft(S[i])
            a = t
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
    }

    private companion object {
        val S = IntArray(64) { i ->
            val r = i shr 4
            val shifts = when (r) {
                0 -> intArrayOf(7, 12, 17, 22)
                1 -> intArrayOf(5, 9, 14, 20)
                2 -> intArrayOf(4, 11, 16, 23)
                else -> intArrayOf(6, 10, 15, 21)
            }
            shifts[i and 3]
        }

        // floor(abs(sin(i + 1)) * 2^32), as RFC 1321 lists them.
        val K = intArrayOf(
            0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db.toInt(), 0xc1bdceee.toInt(), 0xf57c0faf.toInt(), 0x4787c62a.toInt(), 0xa8304613.toInt(), 0xfd469501.toInt(),
            0x698098d8.toInt(), 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(), 0x6b901122.toInt(), 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821.toInt(),
            0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51.toInt(), 0xe9b6c7aa.toInt(), 0xd62f105d.toInt(), 0x02441453.toInt(), 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
            0x21e1cde6.toInt(), 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed.toInt(), 0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9.toInt(), 0x8d2a4c8a.toInt(),
            0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122.toInt(), 0xfde5380c.toInt(), 0xa4beea44.toInt(), 0x4bdecfa9.toInt(), 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
            0x289b7ec6.toInt(), 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05.toInt(), 0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8.toInt(), 0xc4ac5665.toInt(),
            0xf4292244.toInt(), 0x432aff97.toInt(), 0xab9423a7.toInt(), 0xfc93a039.toInt(), 0x655b59c3.toInt(), 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
            0x6fa87e4f.toInt(), 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1.toInt(), 0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb.toInt(), 0xeb86d391.toInt(),
        )
    }
}
