package io.github.yuroyami.archivekodec.archive.rar

/**
 * BLAKE2sp with a 32-byte digest, the hash RAR5 keeps in a file header's hash record: eight
 * BLAKE2s leaves (fanout 8, depth 2, inner length 32) take the input's 64-byte blocks in turn,
 * and a root BLAKE2s hashes their eight digests. The last leaf and the root are last nodes.
 *
 * Written from RFC 7693 (BLAKE2s) and the BLAKE2 paper's description of the parallel modes
 * (Aumasson, Neves, Wilcox-O'Hearn and Winnerlein, 2013); checked against Python's `hashlib`,
 * whose `blake2s` takes the same tree parameters.
 */
internal class Blake2sp {
    private val leaves = Array(DEGREE) { Blake2s(nodeOffset = it, nodeDepth = 0, lastNode = it == DEGREE - 1) }
    private var position = 0L

    fun update(data: ByteArray, offset: Int, length: Int) {
        var i = offset
        val end = offset + length
        while (i < end) {
            val inBlock = (position and 63).toInt()
            val n = minOf(64 - inBlock, end - i)
            leaves[((position ushr 6) and (DEGREE - 1).toLong()).toInt()].update(data, i, n)
            i += n
            position += n
        }
    }

    fun digest(): ByteArray {
        val root = Blake2s(nodeOffset = 0, nodeDepth = 1, lastNode = true)
        for (leaf in leaves) {
            val d = leaf.digest()
            root.update(d, 0, d.size)
        }
        return root.digest()
    }

    /** One BLAKE2s node of the tree, unkeyed, with a 32-byte digest. */
    private class Blake2s(nodeOffset: Int, nodeDepth: Int, private val lastNode: Boolean) {
        private val h = IntArray(8) { IV[it] }
        private val block = ByteArray(64)
        private var filled = 0
        private var counter = 0L
        private val m = IntArray(16)
        private val v = IntArray(16)

        init {
            // The parameter block: digest length 32, no key, fanout 8, depth 2, leaf length 0,
            // the node offset, the node depth and the inner length 32.
            h[0] = h[0] xor (32 or (DEGREE shl 16) or (2 shl 24))
            h[2] = h[2] xor nodeOffset
            h[3] = h[3] xor ((nodeDepth shl 16) or (32 shl 24))
        }

        fun update(data: ByteArray, offset: Int, length: Int) {
            var i = offset
            val end = offset + length
            while (i < end) {
                // The last block is held back, so the final one can carry its flags.
                if (filled == 64) {
                    counter += 64
                    compress(false)
                    filled = 0
                }
                val n = minOf(64 - filled, end - i)
                data.copyInto(block, filled, i, i + n)
                filled += n
                i += n
            }
        }

        fun digest(): ByteArray {
            counter += filled
            block.fill(0, filled, 64)
            compress(true)
            return ByteArray(32) { (h[it / 4] ushr (8 * (it % 4))).toByte() }
        }

        private fun compress(last: Boolean) {
            for (j in 0 until 16) {
                m[j] = (block[4 * j].toInt() and 0xFF) or ((block[4 * j + 1].toInt() and 0xFF) shl 8) or
                    ((block[4 * j + 2].toInt() and 0xFF) shl 16) or ((block[4 * j + 3].toInt() and 0xFF) shl 24)
            }
            for (j in 0 until 8) {
                v[j] = h[j]
                v[j + 8] = IV[j]
            }
            v[12] = v[12] xor counter.toInt()
            v[13] = v[13] xor (counter ushr 32).toInt()
            if (last) {
                v[14] = v[14].inv()
                if (lastNode) v[15] = v[15].inv()
            }
            for (round in 0 until 10) {
                val s = round * 16
                g(0, 4, 8, 12, m[SIGMA[s]], m[SIGMA[s + 1]])
                g(1, 5, 9, 13, m[SIGMA[s + 2]], m[SIGMA[s + 3]])
                g(2, 6, 10, 14, m[SIGMA[s + 4]], m[SIGMA[s + 5]])
                g(3, 7, 11, 15, m[SIGMA[s + 6]], m[SIGMA[s + 7]])
                g(0, 5, 10, 15, m[SIGMA[s + 8]], m[SIGMA[s + 9]])
                g(1, 6, 11, 12, m[SIGMA[s + 10]], m[SIGMA[s + 11]])
                g(2, 7, 8, 13, m[SIGMA[s + 12]], m[SIGMA[s + 13]])
                g(3, 4, 9, 14, m[SIGMA[s + 14]], m[SIGMA[s + 15]])
            }
            for (j in 0 until 8) h[j] = h[j] xor v[j] xor v[j + 8]
        }

        private fun g(a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
            v[a] += v[b] + x
            v[d] = (v[d] xor v[a]).rotateRight(16)
            v[c] += v[d]
            v[b] = (v[b] xor v[c]).rotateRight(12)
            v[a] += v[b] + y
            v[d] = (v[d] xor v[a]).rotateRight(8)
            v[c] += v[d]
            v[b] = (v[b] xor v[c]).rotateRight(7)
        }
    }

    private companion object {
        const val DEGREE = 8

        val IV = intArrayOf(
            0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
            0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19,
        )

        val SIGMA = intArrayOf(
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3,
            11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4,
            7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8,
            9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13,
            2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9,
            12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11,
            13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10,
            6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5,
            10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0,
        )
    }
}
