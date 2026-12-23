package io.github.yuroyami.archivekodec.crypto.builtin

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.checksum.BlockHash
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.checksum.checkedChecksumEnd
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.Hasher

/**
 * A hash, or an HMAC when [key] is given, on the library's own SHA code. The states after the two
 * key blocks of an HMAC are computed once and copied for each message.
 */
@OptIn(ArchiveKodecImplementationApi::class)
internal class KotlinHasher(hash: CryptoHash, key: ByteArray?) : Hasher {
    override val size: Int = hash.size
    private val sha: BlockHash = when (hash) {
        CryptoHash.SHA1 -> Sha1()
        CryptoHash.SHA256 -> Sha256()
    }
    private var inner: IntArray? = null
    private var outer: IntArray? = null
    private val scratch = ByteArray(size)

    init {
        if (key != null) {
            val pad = ByteArray(64)
            if (key.size > 64) {
                sha.update(key)
                sha.digestInto(pad, 0)
                sha.reset()
            } else {
                key.copyInto(pad)
            }
            for (i in 0 until 64) pad[i] = (pad[i].toInt() xor 0x36).toByte()
            sha.update(pad)
            inner = sha.state()
            sha.reset()
            for (i in 0 until 64) pad[i] = (pad[i].toInt() xor (0x36 xor 0x5C)).toByte()
            sha.update(pad)
            outer = sha.state()
            pad.fill(0)
            start()
        }
    }

    private fun start() {
        val state = inner
        if (state == null) sha.reset() else sha.restore(state, 64)
    }

    override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)

    override fun finishInto(out: ByteArray, offset: Int) {
        checkedChecksumEnd(out.size, offset, size)
        val state = outer
        if (state != null) {
            sha.digestInto(scratch, 0)
            sha.restore(state, 64)
            sha.update(scratch)
        }
        sha.digestInto(out, offset)
        start()
    }

    override fun close() {
        inner?.fill(0)
        outer?.fill(0)
        scratch.fill(0)
        sha.clear()
    }
}
