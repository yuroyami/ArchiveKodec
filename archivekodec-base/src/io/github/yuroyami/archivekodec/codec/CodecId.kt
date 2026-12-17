package io.github.yuroyami.archivekodec.codec

import kotlin.jvm.JvmField

/**
 * Open compression identifier, compared by its lowercase ASCII [name]. Construct
 * application identifiers with `CodecId("my-codec")`; equal names identify the
 * same codec even when constructed separately. Names are codec identifiers, not
 * HTTP Content-Encoding aliases. Availability belongs to a [CodecRegistry].
 *
 * This ordinary immutable class is not an enum: there is no exhaustive
 * list or ordinal. Keep an `else` branch when dispatching on identifiers.
 *
 * @throws IllegalArgumentException if [name] is empty, does not start with an ASCII
 * letter/digit, or contains characters other than ASCII letters/digits, `.`, `_`, `+`, `-`.
 */
public class CodecId @Throws(IllegalArgumentException::class) public constructor(name: String) {
    /** Canonical lowercase ASCII identifier. */
    public val name: String

    init {
        fun letterOrDigit(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        require(name.isNotEmpty() && letterOrDigit(name[0]) && name.all { letterOrDigit(it) || it in "._+-" }) {
            "codec name must be a nonempty ASCII identifier beginning with a letter or digit"
        }
        this.name = name.lowercase()
    }

    /** Human-readable codec name; the same canonical value as [name]. */
    public val displayName: String get() = name

    /** Compare canonical names; implementation availability is not part of identity. */
    override fun equals(other: Any?): Boolean = other is CodecId && name == other.name

    /** Hash the canonical name. */
    override fun hashCode(): Int = name.hashCode()

    /** Return the canonical name. */
    override fun toString(): String = name

    /** Well-known identifiers, including formats without a built-in implementation. */
    public companion object {
        /** Uncompressed bytes, with no framing or transformation. */
        @JvmField public val STORE: CodecId = CodecId("store")
        /** Raw DEFLATE compression as defined by RFC 1951. */
        @JvmField public val DEFLATE: CodecId = CodecId("deflate")
        /** PKWARE Deflate64 ("enhanced deflate"), ZIP method 9: a 64 KiB window and longer matches. */
        @JvmField public val DEFLATE64: CodecId = CodecId("deflate64")
        /** DEFLATE with RFC 1950 zlib framing. */
        @JvmField public val ZLIB: CodecId = CodecId("zlib")
        /** DEFLATE with RFC 1952 gzip framing. */
        @JvmField public val GZIP: CodecId = CodecId("gzip")
        /** LZ4 frame compression, including headers and block boundaries. */
        @JvmField public val LZ4: CodecId = CodecId("lz4")
        /** Raw Snappy blocks, without stream framing. */
        @JvmField public val SNAPPY: CodecId = CodecId("snappy")
        /** Standard Snappy stream framing with masked CRC-32C checksums. */
        @JvmField public val SNAPPY_FRAMED: CodecId = CodecId("snappy-framed")
        /** Bzip2 block-sorting compression. */
        @JvmField public val BZIP2: CodecId = CodecId("bzip2")
        /** Lempel-Ziv-Markov chain compression. */
        @JvmField public val LZMA: CodecId = CodecId("lzma")
        /** Chunked LZMA2 compression, used by XZ and 7z. */
        @JvmField public val LZMA2: CodecId = CodecId("lzma2")
        /** Unix `compress` (`.Z`): LZW with 9- to 16-bit codes in block mode. */
        @JvmField public val COMPRESS: CodecId = CodecId("compress")
        /** lzop (`.lzo`): LZO1X blocks with Adler-32 or CRC-32 checks. */
        @JvmField public val LZOP: CodecId = CodecId("lzop")
        /** lzip (`.lz`): LZMA members with a CRC-32 and size trailer. */
        @JvmField public val LZIP: CodecId = CodecId("lzip")
        /** XZ compressed-stream container. */
        @JvmField public val XZ: CodecId = CodecId("xz")
        /** Zstandard compression. */
        @JvmField public val ZSTD: CodecId = CodecId("zstd")
        /** Brotli compression. */
        @JvmField public val BROTLI: CodecId = CodecId("brotli")
        /** Prediction by partial matching compression. */
        @JvmField public val PPMD: CodecId = CodecId("ppmd")
        /** LZW with 9- to 12-bit codes, in the form PDF's `LZWDecode` and TIFF use by default. */
        @JvmField public val LZW: CodecId = CodecId("lzw")
        /** PackBits run-length coding, as TIFF compression 32773 uses it. */
        @JvmField public val PACKBITS: CodecId = CodecId("packbits")
        /** PalmDOC compression, the LZ77 variant of PalmDOC and MOBI text records. */
        @JvmField public val PALMDOC: CodecId = CodecId("palmdoc")
        /**
         * LZX as a Microsoft cabinet folder holds it: an E8 translation header, then verbatim,
         * aligned-offset and uncompressed blocks over a 2^15 to 2^21 byte window, the output in
         * 32 KiB frames. The stream does not name its window.
         */
        @JvmField public val LZX: CodecId = CodecId("lzx")
        /**
         * XPRESS Huffman (LZ77+Huffman, [MS-XCA] 2.1), Windows' `COMPRESSION_FORMAT_XPRESS_HUFF`
         * and the chunks of WIM images: a code table and the coded data per 64 KiB, ending with
         * the end-of-data symbol.
         */
        @JvmField public val XPRESS_HUFFMAN: CodecId = CodecId("xpress-huffman")
        /** LZNT1 ([MS-XCA] 2.5), the compression of NTFS files: independent 4 KiB chunks. */
        @JvmField public val LZNT1: CodecId = CodecId("lznt1")
        /** A raw LZO1X stream, as liblzo's `lzo1x_*_compress` write it, ending with its end marker. */
        @JvmField public val LZO1X: CodecId = CodecId("lzo1x")
    }
}
