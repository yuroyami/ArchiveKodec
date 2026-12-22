package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.checksum.Md5
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.checksum.Sha512

/** A running message digest of one of the algorithms XAR names. */
internal interface XarDigest {
    fun update(data: ByteArray, offset: Int, length: Int)
    fun digest(): ByteArray

    companion object {
        /**
         * The digest for a XAR checksum style, or null when this reader cannot compute it (none
         * that Apple's xar or libarchive write), in which case the checksum goes unchecked.
         */
        fun of(style: String): XarDigest? = when (style.lowercase()) {
            "sha1", "sha" -> object : XarDigest {
                private val sha = Sha1()
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            "sha224", "sha256" -> object : XarDigest {
                private val sha = Sha256(if (style.lowercase() == "sha224") 224 else 256)
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            "sha384", "sha512" -> object : XarDigest {
                private val sha = Sha512(if (style.lowercase() == "sha384") 384 else 512)
                override fun update(data: ByteArray, offset: Int, length: Int) = sha.update(data, offset, length)
                override fun digest(): ByteArray = sha.digest()
            }
            "md5" -> object : XarDigest {
                private val md5 = Md5()
                override fun update(data: ByteArray, offset: Int, length: Int) = md5.update(data, offset, length)
                override fun digest(): ByteArray = md5.digest()
            }
            else -> null
        }
    }
}
