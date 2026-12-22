package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.CodecId

/**
 * Compression methods supported by [ZipWriter] and [ZipStreamWriter]. [STORED] writes bytes
 * unchanged; [DEFLATED] uses raw DEFLATE and is the default. Both are built in.
 * `EntrySpec.method` picks one by its codec id, such as `CodecId.ZSTD`. The others are encoded by the module that implements them, found through the
 * writer's codec registry, so `archivekodec-zip` depends on
 * none of them: pass `Codecs.REGISTRY` of the umbrella artifact, or a module's
 * `register(ZipWriter.METHODS)`. Without it, writing such an entry fails and names the module.
 *
 * [code] is the ZIP wire identifier; persist it rather than an enum ordinal.
 * More supported methods may be added, so caller `when` expressions need `else`.
 */
public enum class ZipMethod(
    /** ZIP wire method number, independent of the enum ordinal. */
    public val code: Int,
) {
    /** Store member bytes without compression. */
    STORED(0),
    /** Compress member bytes as a raw DEFLATE stream. */
    DEFLATED(8),
    /** Deflate64 (method 9), in `archivekodec-flate`, which `ZipWriter.METHODS` already has. */
    DEFLATE64(9),
    /** bzip2 (method 12), in `archivekodec-bzip2`. */
    BZIP2(12),
    /**
     * LZMA (method 14), in `archivekodec-lzma`: ZIP's LZMA header, then a stream closed by an end
     * marker, announced by general purpose bit 1.
     */
    LZMA(14),
    /** Zstandard (method 93), in `archivekodec-zstd`. */
    ZSTD(93),
    /** xz (method 95), in `archivekodec-lzma`. */
    XZ(95),
    /** PPMd var.I revision 1 (method 98), in `archivekodec-ppmd`. */
    PPMD(98),
    ;

    /** The codec that implements this method, which names it in errors. */
    internal val codec: CodecId get() = when (this) {
        STORED -> CodecId.STORE
        DEFLATED -> CodecId.DEFLATE
        DEFLATE64 -> CodecId.DEFLATE64
        BZIP2 -> CodecId.BZIP2
        LZMA -> CodecId.LZMA
        ZSTD -> CodecId.ZSTD
        XZ -> CodecId.XZ
        PPMD -> CodecId.PPMD
    }

    /** The version needed to extract, by APPNOTE 4.4.3: 2.0, 2.1 for Deflate64, 4.6 for bzip2, 6.3 for the rest. */
    internal val versionNeeded: Int get() = when (this) {
        STORED, DEFLATED -> 20
        DEFLATE64 -> 21
        BZIP2 -> 46
        LZMA, ZSTD, XZ, PPMD -> 63
    }

    /** The general purpose bits the method's stream needs: bit 1, "end marker written", for LZMA. */
    internal val flags: Int get() = if (this == LZMA) 0x0002 else 0

    internal companion object {
        /** The method of [id], or null when ZIP writing has none for it. */
        fun of(id: CodecId): ZipMethod? = entries.firstOrNull { it.codec == id }
    }
}
