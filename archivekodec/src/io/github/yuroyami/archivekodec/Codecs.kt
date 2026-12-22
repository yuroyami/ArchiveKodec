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
import io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliEncoderCodec
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codec
import io.github.yuroyami.archivekodec.codec.deflate.Deflate64Codec
import io.github.yuroyami.archivekodec.codec.deflate.DeflateCodec
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Codec
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzipCodec
import io.github.yuroyami.archivekodec.codec.lzma.Lzma2Codec
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodec
import io.github.yuroyami.archivekodec.codec.lzma.XzCodec
import io.github.yuroyami.archivekodec.codec.lzo.LzopCodec
import io.github.yuroyami.archivekodec.codec.lzo.Lzo1xCodec
import io.github.yuroyami.archivekodec.codec.cabwim.CabWimCodecs
import io.github.yuroyami.archivekodec.codec.cabwim.Lznt1Codec
import io.github.yuroyami.archivekodec.codec.cabwim.LzxCodec
import io.github.yuroyami.archivekodec.codec.cabwim.XpressHuffmanCodec
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.codec.lzw.CompressCodec
import io.github.yuroyami.archivekodec.codec.lzw.LzwCodec
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsCodec
import io.github.yuroyami.archivekodec.codec.palmdoc.PalmdocCodec
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyFramedCodec
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodec
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliEncoderCodecs
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodecs
import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.codec.document.DocumentCodecs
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
     * Raw LZO1X, as lzop's blocks hold it and up to its end marker. Encoding takes lzop's levels
     * 1 to 9 (LevelOptions, 3 by default): LZO1X-1 up to 6, an LZO1X-999 style search from 7.
     */
    @JvmStatic
    public val LZO1X: Codec get() = Lzo1xCodec

    /**
     * LZX as a cabinet folder holds it: an E8 header, then 32 KiB frames of verbatim, aligned and
     * uncompressed blocks. Decoding takes a 2 MiB window; `CabWimCodecs.decoder` takes others.
     * Encoding takes [LzxOptions] or LevelOptions: wimlib's levels 1 to 100 (50 by default), the
     * window and E8 translation.
     */
    @JvmStatic
    public val LZX: Codec get() = LzxCodec

    /**
     * XPRESS Huffman (MS-XCA LZ77+Huffman) as a stream of 64 KiB blocks, each with its own
     * table, ending with the end-of-data symbol. Encoding takes wimlib's levels 1 to 100
     * (LevelOptions, 50 by default).
     */
    @JvmStatic
    public val XPRESS_HUFFMAN: Codec get() = XpressHuffmanCodec

    /** LZNT1 (MS-XCA), NTFS's compression: 4 KiB chunks, each compressed or stored. */
    @JvmStatic
    public val LZNT1: Codec get() = Lznt1Codec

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
     * is inflated on first use. Encoding takes qualities 0 to 11 (BrotliOptions or
     * LevelOptions, 1 by default) and writes what the reference encoder writes.
     */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliEncoderCodec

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
    public val PACKBITS: Codec get() = PackBitsCodec

    /** LZFSE streams, Apple's own format, as `lzfse -encode` writes them. */
    @JvmStatic
    public val LZFSE: Codec get() = LzfseCodecs.LZFSE

    /** Raw LZVN streams, as in Apple's compressed files. */
    @JvmStatic
    public val LZVN: Codec get() = LzfseCodecs.LZVN

    /** PalmDOC compression of one PalmDOC or MOBI text record. */
    @JvmStatic
    public val PALMDOC: Codec get() = PalmdocCodec

    /** The codec for [id], or null if not yet implemented. */
    @JvmStatic
    public fun byId(id: CodecId): Codec? = REGISTRY.byId(id)

    /**
     * Look up a [CodecId.name], ignoring case. Unknown or unavailable names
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
    public val REGISTRY: CodecRegistry = listOf<(CodecRegistry) -> CodecRegistry>(
        FlateCodecs::register, Bzip2Codecs::register, LzmaCodecs::register, ZstdCodecs::register,
        BrotliEncoderCodecs::register, PpmdCodecs::register, FastCodecs::register, DocumentCodecs::register,
        CabWimCodecs::register, LzfseCodecs::register,
    ).fold(CodecRegistry.EMPTY.with(STORE).withMethod("zip", "0", CodecId.STORE)) { registry, register -> register(registry) }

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
