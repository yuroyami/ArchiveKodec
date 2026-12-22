package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.checksum.Md5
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
            1 -> object : RpmDigest {
                private val md5 = Md5()
                override fun update(data: ByteArray, offset: Int, length: Int) = md5.update(data, offset, length)
                override fun digest(): ByteArray = md5.digest()
            }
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
