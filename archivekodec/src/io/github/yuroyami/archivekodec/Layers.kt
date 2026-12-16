package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzo.Lzop
import io.github.yuroyami.archivekodec.codec.snappy.SnappyFraming
import io.github.yuroyami.archivekodec.util.readU16Be
import io.github.yuroyami.archivekodec.util.readU32Be
import io.github.yuroyami.archivekodec.wrapper.hasZlibHeader
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.archive.u8

/**
 * The compressed-stream descriptors of [Formats.REGISTRY]: the layers that
 * [io.github.yuroyami.archivekodec.ArchiveKodec.open] removes, and the streams it only names.
 */
internal object Layers {
    val GZIP = FormatSpec.layer(ArchiveFormat.GZIP, { header, _ -> header.hasPrefix(0x1F, 0x8B) }, CodecId.GZIP)
    val XZ = FormatSpec.layer(ArchiveFormat.XZ, { header, _ -> header.hasPrefix(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) }, CodecId.XZ)
    val ZSTD = FormatSpec.layer(ArchiveFormat.ZSTD, { header, _ -> header.hasPrefix(0x28, 0xB5, 0x2F, 0xFD) }, CodecId.ZSTD)
    val LZIP = FormatSpec.layer(ArchiveFormat.LZIP, { header, _ -> header.hasPrefix(0x4C, 0x5A, 0x49, 0x50, 0x01) }, CodecId.LZIP)
    val COMPRESS = FormatSpec.layer(ArchiveFormat.COMPRESS, { header, _ ->
        header.hasPrefix(0x1F, 0x9D) && (header.u8(2) and 0x1F) in 9..16
    }, CodecId.COMPRESS)
    val LZOP = FormatSpec.layer(ArchiveFormat.LZOP, { header, _ -> Lzop.isLzop(header) }, CodecId.LZOP)
    val LZ4 = FormatSpec.layer(ArchiveFormat.LZ4, { header, _ -> header.hasPrefix(0x04, 0x22, 0x4D, 0x18) }, CodecId.LZ4)
    val SNAPPY = FormatSpec.layer(ArchiveFormat.SNAPPY, { header, _ -> SnappyFraming.hasIdentifier(header) }, CodecId.SNAPPY_FRAMED)
    val BZIP2 = FormatSpec.layer(ArchiveFormat.BZIP2, { header, _ -> isBzip2(header) }, CodecId.BZIP2)

    /** A zlib stream is recognized from its header and first block type, but never opened. */
    val ZLIB = FormatSpec.recognized(ArchiveFormat.ZLIB) { header, _ -> isZlib(header) }

    /** LZMA-alone and brotli have no reliable signature, so they are only selected by id. */
    val LZMA = FormatSpec.recognized(ArchiveFormat.LZMA) { _, _ -> false }
    val BROTLI = FormatSpec.recognized(ArchiveFormat.BROTLI) { _, _ -> false }

    private fun isBzip2(header: ByteArray): Boolean {
        if (header.size < 10 || !header.hasPrefix(0x42, 0x5A, 0x68) || header[3].toInt() !in '1'.code..'9'.code) return false
        val marker = (readU32Be(header, 4) shl 16) or readU16Be(header, 8).toLong()
        return marker == 0x314159265359L || marker == 0x177245385090L
    }

    private fun isZlib(header: ByteArray): Boolean {
        if (!hasZlibHeader(header)) return false
        val flg = header[1].toInt() and 0xFF
        // FDICT inserts four DICTID bytes before the first DEFLATE block.
        val blockOffset = if ((flg and 0x20) != 0) 6 else 2
        if (header.size <= blockOffset) return blockOffset == 2
        return ((header[blockOffset].toInt() ushr 1) and 3) != 3
    }
}
