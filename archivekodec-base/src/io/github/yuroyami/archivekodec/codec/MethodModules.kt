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

    private val MODULES: Map<String, Module> = buildMap {
        fun put(module: Module, vararg ids: CodecId) { for (id in ids) put(id.name, module) }
        put(Module("archivekodec-flate", "FlateCodecs"), CodecId.DEFLATE, CodecId.DEFLATE64, CodecId.GZIP, CodecId.ZLIB)
        put(Module("archivekodec-bzip2", "Bzip2Codecs"), CodecId.BZIP2)
        put(Module("archivekodec-lzma", "LzmaCodecs"), CodecId.LZMA, CodecId.LZMA2, CodecId.XZ, CodecId.LZIP)
        put(Module("archivekodec-zstd", "ZstdCodecs"), CodecId.ZSTD)
        put(Module("archivekodec-ppmd", "PpmdCodecs"), CodecId.PPMD)
        put(Module("archivekodec-brotli", "BrotliCodecs"), CodecId.BROTLI)
        put(Module("archivekodec-fast", "FastCodecs"), CodecId.LZ4, CodecId.SNAPPY, CodecId.SNAPPY_FRAMED, CodecId.LZOP)
        put(Module("archivekodec-document", "DocumentCodecs"), CodecId.LZW, CodecId.COMPRESS, CodecId.PACKBITS, CodecId.PALMDOC)
    }

    /** The coordinates (`group:artifact`) of the module that implements [id], or null for none. */
    @JvmStatic
    public fun artifact(id: CodecId): String? = MODULES[id.name]?.let { "$GROUP:${it.artifact}" }

    /**
     * The message for [what] (such as `ZIP method 93`), whose codec is [id], when the reader's
     * registry has no decoder for it: the module to add and the registry to pass, or, for a codec
     * no module implements, that it is not implemented.
     */
    @JvmStatic
    public fun missing(what: String, id: CodecId): String {
        val module = MODULES[id.name] ?: return "$what (${id.name}) is not implemented"
        return "$what (${id.name}) has no decoder in this reader's registry. It is in $GROUP:${module.artifact}: " +
            "add that module and open with ArchiveOpenOptions { codecs = ${module.registrar}.register(<the reader's METHODS>) }, " +
            "or use $GROUP:archivekodec, whose Codecs.REGISTRY has every module"
    }
}
