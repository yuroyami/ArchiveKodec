package io.github.yuroyami.archivekodec

import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.codec.snappy.Snappy
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.archivekodec.codec.packbits.PackBits
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Store
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodec
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codec
import io.github.yuroyami.archivekodec.codec.deflate.Deflate64Codec
import io.github.yuroyami.archivekodec.codec.deflate.DeflateCodec
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Codec
import io.github.yuroyami.archivekodec.codec.lzma.LzipCodec
import io.github.yuroyami.archivekodec.codec.lzma.Lzma2Codec
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodec
import io.github.yuroyami.archivekodec.codec.lzma.XzCodec
import io.github.yuroyami.archivekodec.codec.lzo.LzopCodec
import io.github.yuroyami.archivekodec.codec.lzw.CompressCodec
import io.github.yuroyami.archivekodec.codec.lzw.LzwCodec
import io.github.yuroyami.archivekodec.codec.packbits.PackbitsCodec
import io.github.yuroyami.archivekodec.codec.palmdoc.PalmdocCodec
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyFramedCodec
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodec
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Methods
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.codec.lzo.LzoMethods
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdMethods
import io.github.yuroyami.archivekodec.codec.zstd.ZstdMethods
import io.github.yuroyami.archivekodec.wrapper.GzipCodec
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec

/**
 * Built-in codec implementations, each adapting a low-level engine
 * ([Deflate]/[Inflate], [Gzip], [Zlib], [Store]) to the [Codec] contract.
 * Lookups delegate to [REGISTRY]. Customize an immutable registry
 * with [CodecRegistry.with] and pass it to a ZIP reader to replace these engines.
 */
public object Codecs {

    /** Identity transform; decompression still enforces the supplied limits. */
    @JvmStatic
    public val STORE: Codec get() = Store

    /** Raw DEFLATE without a wrapper header or checksum. */
    @JvmStatic
    public val DEFLATE: Codec get() = DeflateCodec

    /**
     * Raw Deflate64 (PKWARE "enhanced deflate", ZIP method 9). Decoding and encoding both use
     * the 64 KiB window and matches up to 65,538 bytes, so the output is not plain DEFLATE.
     */
    @JvmStatic
    public val DEFLATE64: Codec get() = Deflate64Codec

    /**
     * bzip2 at block size level 9, or the level of
     * [io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options]. Decoding accepts any level, concatenated streams
     * and randomised blocks, and verifies the block and stream CRCs.
     */
    @JvmStatic
    public val BZIP2: Codec get() = Bzip2Codec

    /**
     * The `.lzma` ("LZMA alone") format: a 13-byte header, then one LZMA stream. Decoding
     * accepts a known size or an end marker; encoding writes the size and no marker, with a
     * dictionary of the input size rounded up, at most 8 MiB.
     * ZIP readers decode method 14's own framing through this codec's registration.
     */
    @JvmStatic
    public val LZMA: Codec get() = LzmaCodec

    /** Raw LZMA2 chunks, as 7z stores them; decoding allows any dictionary distance, encoding uses at most 8 MiB. */
    @JvmStatic
    public val LZMA2: Codec get() = Lzma2Codec

    /**
     * The .xz container. Decoding verifies CRC-32, CRC-64 and SHA-256 checks and the index,
     * accepts concatenated streams, the delta filter and the x86, PowerPC, IA-64, ARM,
     * ARM-Thumb, SPARC and ARM64 branch filters, and refuses RISC-V by name. Encoding
     * writes one LZMA2 block with a CRC-64 check and a dictionary of at most 8 MiB.
     */
    @JvmStatic
    public val XZ: Codec get() = XzCodec

    /**
     * lzip (`.lz`, version 1): LZMA members ending with an end marker, each with a CRC-32, data
     * size and member size trailer. Decoding joins concatenated members and checks every
     * trailer; encoding writes one member with a dictionary of at most 8 MiB.
     */
    @JvmStatic
    public val LZIP: Codec get() = LzipCodec

    /**
     * Unix `compress` (`.Z`): LZW with codes of 9 up to 16 bits, least significant bit first.
     * Decoding accepts maximum widths 10 to 16 (9 is refused) and block mode on or off.
     * Encoding uses 16 bits and block mode, clearing the table when the ratio stops improving,
     * as ncompress does.
     */
    @JvmStatic
    public val COMPRESS: Codec get() = CompressCodec

    /**
     * lzop (`.lzo`): LZO1X blocks of up to 64 MiB with Adler-32 or CRC-32 checks of either side.
     * Decoding checks the header and every block checksum and refuses filters and multi-part
     * files. Encoding writes 256 KiB blocks with greedy LZO1X matches and Adler-32 checks.
     */
    @JvmStatic
    public val LZOP: Codec get() = LzopCodec

    /**
     * Zstandard (RFC 8878). Decoding handles every block and table mode, repeat offsets,
     * skippable and concatenated frames, and verifies the xxHash64 content checksum;
     * dictionary frames are refused. Encoding writes one frame with predefined tables and a
     * window of at most 8 MiB, the most RFC 8878 asks a decoder to support.
     */
    @JvmStatic
    public val ZSTD: Codec get() = ZstdCodec

    /**
     * Brotli (RFC 7932), as in `Content-Encoding: br`. Decoding handles every meta-block
     * kind, context modelling, block switching and the built-in static dictionary, which
     * is inflated on first use. Encoding writes valid streams without context modelling or
     * dictionary references, so it compresses less than the reference encoder.
     */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliCodec

    /**
     * PPMd var.I revision 1 in ZIP's framing (method 98): a two-byte header with the model
     * order, memory and restore method, then the coded data and an end marker. Decoding
     * supports the restart and cut-off restore methods; encoding uses order 6, up to 16 MiB
     * of model memory and restart. 7z's PPMd var.H is read by the 7z reader itself.
     */
    @JvmStatic
    public val PPMD: Codec get() = PpmdCodec

    /** Gzip framing; decoding concatenates members and also accepts one zlib stream. */
    @JvmStatic
    public val GZIP: Codec get() = GzipCodec

    /**
     * Zlib framing with Adler-32 validation. Options may set a preset dictionary; decoding one
     * needs `Zlib.decompress(stream, limits, dictionary)`, since this codec takes none.
     */
    @JvmStatic
    public val ZLIB: Codec get() = ZlibCodec

    /** LZ4 frame codec; decoding supports linked blocks and concatenated frames. */
    @JvmStatic
    public val LZ4: Codec get() = Lz4Codec

    /** Snappy raw-block codec with greedy back-reference compression. */
    @JvmStatic
    public val SNAPPY: Codec get() = SnappyCodec

    /** Standard Snappy framing with per-chunk CRC-32C validation; [SNAPPY] handles raw blocks. */
    @JvmStatic
    public val SNAPPY_FRAMED: Codec get() = SnappyFramedCodec

    /**
     * LZW in the form of PDF's `LZWDecode` with `EarlyChange` 1 and of TIFF compression 5. Encoding
     * takes [LzwOptions] for the GIF and old-style TIFF forms; [Lzw] decodes them, with an expected size.
     */
    @JvmStatic
    public val LZW: Codec get() = LzwCodec

    /**
     * TIFF's PackBits. Encoding takes [PackBitsOptions] for PDF's `RunLengthDecode`; [PackBits]
     * decodes it, with an expected size.
     */
    @JvmStatic
    public val PACKBITS: Codec get() = PackbitsCodec

    /** PalmDOC compression of one PalmDOC or MOBI text record. */
    @JvmStatic
    public val PALMDOC: Codec get() = PalmdocCodec

    /** The codec for [id], or null if not yet implemented. */
    @JvmStatic
    public fun byId(id: CodecId): Codec? = REGISTRY.byId(id)

    /**
     * Look up a [CodecId.displayName], ignoring case. Unknown or unavailable names
     * return null. Names are codec identifiers, not HTTP Content-Encoding aliases;
     * `deflate` selects raw DEFLATE and `snappy` selects raw Snappy blocks.
     */
    @JvmStatic
    public fun byName(name: String): Codec? = REGISTRY.byName(name)

    /**
     * Decoder for a compressed-stream [format], or null for containers, unknown
     * formats and unavailable codecs. [ArchiveFormat.SNAPPY] selects framed Snappy.
     */
    @JvmStatic
    public fun byFormat(format: ArchiveFormat): Codec? = formatCodec(format)?.let { REGISTRY.byId(it) }

    /** Ids of the codecs available right now. */
    @JvmStatic
    public val implemented: List<CodecId> get() = REGISTRY.implemented

    /**
     * Built-in engines and known ZIP wire mappings. STORE (0), DEFLATE (8),
     * DEFLATE64 (9), BZIP2 (12), LZMA (14), ZSTD (93), XZ (95) and PPMD (98) are all available,
     * and so is every 7z coder and SquashFS compressor the built-in readers know.
     */
    @JvmField
    public val REGISTRY: CodecRegistry = listOf(
        STORE, DEFLATE, DEFLATE64, BZIP2, LZMA, LZMA2, XZ,
        LZIP, ZSTD, BROTLI, PPMD, GZIP, ZLIB, LZ4, SNAPPY,
        SNAPPY_FRAMED, LZW, PACKBITS, PALMDOC, COMPRESS, LZOP,
    ).fold(CodecRegistry.EMPTY) { registry, codec -> registry.with(codec) }.let {
        mapOf(0 to STORE, 8 to DEFLATE, 9 to DEFLATE64, 12 to BZIP2,
            14 to LZMA, 93 to ZSTD, 95 to XZ, 98 to PPMD)
            .entries.fold(it) { registry, (method, codec) -> registry.with(codec, method) }
    }.withMethod("zip", "14", LzmaMethods.ZIP_LZMA)
        .withMethod("zip", "98", PpmdMethods.ZIP_PPMD)
        .withMethod("7z", "030101", LzmaMethods.SEVEN_ZIP_LZMA)
        .withMethod("7z", "21", LzmaMethods.SEVEN_ZIP_LZMA2)
        .withMethod("7z", "03", LzmaMethods.SEVEN_ZIP_DELTA)
        .withMethod("7z", "040108", DeflateMethods.SEVEN_ZIP_DEFLATE)
        .withMethod("7z", "040109", DeflateMethods.SEVEN_ZIP_DEFLATE64)
        .withMethod("7z", "040202", Bzip2Methods.SEVEN_ZIP_BZIP2)
        .withMethod("7z", "030401", PpmdMethods.SEVEN_ZIP_PPMD)
        .withMethod("squashfs", "1", DeflateMethods.SQUASHFS_ZLIB)
        .withMethod("squashfs", "2", LzmaMethods.SQUASHFS_LZMA)
        .withMethod("squashfs", "3", LzoMethods.SQUASHFS_LZO)
        .withMethod("squashfs", "4", LzmaMethods.SQUASHFS_XZ)
        .withMethod("squashfs", "5", Lz4Methods.SQUASHFS_LZ4)
        .withMethod("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD)
        .let { registry -> LzmaMethods.SEVEN_ZIP_BRANCH.entries.fold(registry) { r, (id, filter) -> r.withMethod("7z", id, filter) } }

    /** The codec id of a compressed-stream [format], or null for containers and unknown formats. */
    internal fun formatCodec(format: ArchiveFormat): CodecId? = when (format) {
        ArchiveFormat.GZIP -> CodecId.GZIP
        ArchiveFormat.ZLIB -> CodecId.ZLIB
        ArchiveFormat.LZ4 -> CodecId.LZ4
        ArchiveFormat.SNAPPY -> CodecId.SNAPPY_FRAMED
        ArchiveFormat.BZIP2 -> CodecId.BZIP2
        ArchiveFormat.XZ -> CodecId.XZ
        ArchiveFormat.LZIP -> CodecId.LZIP
        ArchiveFormat.COMPRESS -> CodecId.COMPRESS
        ArchiveFormat.LZOP -> CodecId.LZOP
        ArchiveFormat.LZMA -> CodecId.LZMA
        ArchiveFormat.ZSTD -> CodecId.ZSTD
        ArchiveFormat.BROTLI -> CodecId.BROTLI
        else -> null
    }
}
