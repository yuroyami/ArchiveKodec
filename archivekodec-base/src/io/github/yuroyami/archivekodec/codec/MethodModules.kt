package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import kotlin.jvm.JvmStatic

/**
 * Which artifact implements each built-in codec (design/stage-3-module-split.md, D3), so a reader
 * whose registry lacks a method can name the module to add. One table for every format.
 */
@InternalArchiveKodecApi
public object MethodModules {
    /** The Maven group of every ArchiveKodec artifact. */
    public const val GROUP: String = "io.github.yuroyami"

    private class Module(val artifact: String, val registrar: String)

    private val FLATE = Module("archivekodec-flate", "FlateCodecs")
    private val BZIP2 = Module("archivekodec-bzip2", "Bzip2Codecs")
    private val LZMA = Module("archivekodec-lzma", "LzmaCodecs")
    private val ZSTD = Module("archivekodec-zstd", "ZstdCodecs")
    private val PPMD = Module("archivekodec-ppmd", "PpmdCodecs")
    private val BROTLI = Module("archivekodec-brotli", "BrotliCodecs")
    private val FAST = Module("archivekodec-fast", "FastCodecs")
    private val DOCUMENT = Module("archivekodec-document", "DocumentCodecs")

    // A `when` rather than a map, so a reader that never misses a method pays for no map classes.
    private fun module(id: CodecId): Module? = when (id) {
        CodecId.DEFLATE, CodecId.DEFLATE64, CodecId.GZIP, CodecId.ZLIB -> FLATE
        CodecId.BZIP2 -> BZIP2
        CodecId.LZMA, CodecId.LZMA2, CodecId.XZ, CodecId.LZIP -> LZMA
        CodecId.ZSTD -> ZSTD
        CodecId.PPMD -> PPMD
        CodecId.BROTLI -> BROTLI
        CodecId.LZ4, CodecId.SNAPPY, CodecId.SNAPPY_FRAMED, CodecId.LZOP -> FAST
        CodecId.LZW, CodecId.COMPRESS, CodecId.PACKBITS, CodecId.PALMDOC -> DOCUMENT
        else -> null
    }

    /** The coordinates (`group:artifact`) of the module that implements [id], or null for none. */
    @JvmStatic
    public fun artifact(id: CodecId): String? = module(id)?.let { "$GROUP:${it.artifact}" }

    /**
     * The message for [what] (such as `ZIP method 93`), whose codec is [id], when the reader's
     * registry has no decoder for it: the module to add and the registry to pass, or, for a codec
     * no module implements, that it is not implemented.
     */
    @JvmStatic
    public fun missing(what: String, id: CodecId): String {
        val module = module(id) ?: return "$what (${id.name}) is not implemented"
        return "$what (${id.name}) has no decoder in this reader's registry. It is in $GROUP:${module.artifact}: " +
            "add that module and open with ArchiveOpenOptions { codecs = ${module.registrar}.register(<the reader's METHODS>) }, " +
            "or use $GROUP:archivekodec, whose Codecs.REGISTRY has every module"
    }

    /**
     * The message for [what] (such as `ZIP method 14`), whose codec is [id], when a writer's
     * registry has no encoder for it: the module to add and the registry to pass, or, for a codec
     * no module implements, that it is not implemented.
     */
    @JvmStatic
    public fun missingEncoder(what: String, id: CodecId): String {
        val module = module(id) ?: return "$what (${id.name}) is not implemented"
        return "$what (${id.name}) has no encoder in this writer's registry. It is in $GROUP:${module.artifact}: " +
            "add that module and pass ${module.registrar}.register(<the writer's METHODS>) as the writer's codecs, " +
            "or use $GROUP:archivekodec, whose Codecs.REGISTRY has every module"
    }
}
