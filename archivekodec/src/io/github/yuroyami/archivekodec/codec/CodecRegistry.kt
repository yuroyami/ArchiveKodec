package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Methods
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.codec.lzo.LzoMethods
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdMethods
import io.github.yuroyami.archivekodec.codec.zstd.ZstdMethods
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmSynthetic

/**
 * Immutable codec and ZIP-method bindings. Start with [DEFAULT] or [EMPTY], then use [with]
 * to add or replace codecs without changing another reader or the global defaults:
 * `val codecs = CodecRegistry.DEFAULT.with(custom, zipMethod = 93)`.
 * Pass the result to [io.github.yuroyami.archivekodec.archive.zip.ZipReader].
 *
 * Decoders and encoders are registered separately. [with] registers both halves of a [Codec];
 * [withDecoder] and [withEncoder] register one, so a registry used only for reading need not
 * hold an encoder. [byId] and [byName] return a [Codec] only while both of its halves are
 * still registered.
 *
 * Bindings are immutable snapshots, but codec instances are shared, not copied.
 * Custom implementations must keep their [Codec.id] stable and document their
 * own thread-safety. They must decode the payload framing used by the registered
 * ZIP method and enforce [io.github.yuroyami.archivekodec.security.ArchiveLimits]
 * while producing output. Registration does not add a sniffer or an encoder to
 * [io.github.yuroyami.archivekodec.archive.zip.ZipWriter].
 */
public class CodecRegistry private constructor(
    private val codecs: Map<String, Codec>,
    private val decoders: Map<String, Decoder>,
    private val encoders: Map<String, Encoder>,
    private val zipMethods: Map<Int, CodecId>,
    private val methods: Map<String, MethodDecoder> = emptyMap(),
) {
    /** Independent snapshot of the identifiers with a decoder or an encoder, in insertion order. */
    public val implemented: List<CodecId> get() = (decoders.keys + encoders.keys).map { CodecId(it) }

    /** Find a codec registered as a whole by value identity, or null if unavailable. */
    public fun byId(id: CodecId): Codec? = codecs[id.name]

    /** Case-insensitive ASCII codec-name lookup; unknown or invalid names return null. */
    public fun byName(name: String): Codec? =
        if (name.any { it.code > 127 }) null else codecs[name.lowercase()]

    /**
     * The decoder registered for [id], or null. For a built-in codec this is its decoding half, not
     * the [Codec] that [byId] returns, so holding it does not keep the encoder.
     */
    public fun decoder(id: CodecId): Decoder? = decoders[id.name]

    /** The encoder registered for [id], or null. For a built-in codec this is its encoding half. */
    public fun encoder(id: CodecId): Encoder? = encoders[id.name]

    /**
     * Resolve a ZIP wire-method number through this registry, or null when no
     * codec is registered as a whole for it. Numbers outside `0..65535` return null.
     */
    public fun byZipMethod(method: Int): Codec? = zipMethods[method]?.let { byId(it) }

    /**
     * Codec for a recognized compressed-stream [format], or null for containers,
     * unknown formats and unavailable implementations. SNAPPY means framed Snappy.
     */
    @Deprecated("Use Codecs.byFormat, or decoder(id) with the format's codec id")
    public fun byFormat(format: ArchiveFormat): Codec? = formatCodec(format)?.let { byId(it) }

    /**
     * Return a new registry containing [codec], replacing any implementation with
     * the same id in both directions. Existing ZIP bindings for that id use the replacement,
     * including known methods whose engines were previously unavailable. An explicit
     * [zipMethod] adds or replaces that number's binding; other bindings remain.
     * This registry and [DEFAULT] stay unchanged. The codec instance is shared.
     *
     * @throws IllegalArgumentException if [zipMethod] is outside `0..65535`.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun with(codec: Codec, zipMethod: Int? = null): CodecRegistry {
        require(zipMethod == null || zipMethod in 0..65535) { "ZIP method must be in 0..65535" }
        val id = codec.id.name
        return CodecRegistry(codecs + (id to codec), decoders + (id to codec.decodingHalf()), encoders + (id to codec.encodingHalf()),
            if (zipMethod == null) zipMethods else zipMethods + (zipMethod to codec.id), zipTakeover(codec.id, zipMethod))
    }

    /**
     * Return a new registry whose decoder for [decoder]'s id is [decoder]. A codec registered as a
     * whole for that id stops being returned by [byId], since its halves now differ. An explicit
     * [zipMethod] binds that ZIP method number to the id.
     *
     * @throws IllegalArgumentException if [zipMethod] is outside `0..65535`.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun withDecoder(decoder: Decoder, zipMethod: Int? = null): CodecRegistry {
        require(zipMethod == null || zipMethod in 0..65535) { "ZIP method must be in 0..65535" }
        val id = decoder.id.name
        return CodecRegistry(whole(id, decoder, encoders[id]), decoders + (id to decoder), encoders,
            if (zipMethod == null) zipMethods else zipMethods + (zipMethod to decoder.id), zipTakeover(decoder.id, zipMethod))
    }

    /**
     * Return a new registry whose encoder for [encoder]'s id is [encoder]. A codec registered as a
     * whole for that id stops being returned by [byId], since its halves now differ.
     */
    public fun withEncoder(encoder: Encoder): CodecRegistry {
        val id = encoder.id.name
        return CodecRegistry(whole(id, decoders[id], encoder), decoders, encoders + (id to encoder), zipMethods, methods)
    }

    /**
     * Return a registry with every registration of this one and of [other]. Where both register
     * the same id or ZIP method, [other] wins.
     */
    public operator fun plus(other: CodecRegistry): CodecRegistry {
        if (other.isEmpty()) return this
        if (isEmpty()) return other
        val decoding = decoders + other.decoders
        val encoding = encoders + other.encoders
        val whole = LinkedHashMap<String, Codec>()
        for ((id, codec) in codecs + other.codecs) {
            if (decoding[id] === codec.decodingHalf() && encoding[id] === codec.encodingHalf()) whole[id] = codec
        }
        return CodecRegistry(whole, decoding, encoding, zipMethods + other.zipMethods, methods + other.methods)
    }

    /**
     * Return a new registry in which [format]'s wire [method] decodes with [decoder]. The
     * built-in readers resolve their methods here first: ZIP by its method number, `14`; 7z by
     * its coder id in lowercase hex, `030101`; SquashFS by its compressor number, `4`; CAB by
     * `mszip`. A ZIP method bound here is read with this decoder, not the codec bound to the
     * method number.
     */
    public fun withMethod(format: String, method: String, decoder: MethodDecoder): CodecRegistry =
        CodecRegistry(codecs, decoders, encoders, zipMethods, methods + (key(format, method) to decoder))

    /** The decoder bound to [format]'s wire [method], or null. Format ids and methods are compared as given. */
    public fun method(format: String, method: String): MethodDecoder? = methods[key(format, method)]

    private fun isEmpty(): Boolean = decoders.isEmpty() && encoders.isEmpty() && zipMethods.isEmpty() && methods.isEmpty()

    /**
     * [methods] without the ZIP bindings that a registration of [id] takes over: those that
     * decode with [id], and the one for [zipMethod].
     */
    private fun zipTakeover(id: CodecId, zipMethod: Int?): Map<String, MethodDecoder> = methods.filter { (key, decoder) ->
        !(key.startsWith("zip\u0000") && (decoder.id == id || (zipMethod != null && key == key("zip", zipMethod.toString()))))
    }

    private fun key(format: String, method: String): String = "$format\u0000$method"

    /** [codecs] with the entry for [id] kept only when both halves are the same codec. */
    private fun whole(id: String, decoder: Decoder?, encoder: Encoder?): Map<String, Codec> {
        val codec = codecs[id] ?: (decoder as? Codec)?.takeIf { it === encoder }
        return if (codec != null && codec.decodingHalf() === decoder && codec.encodingHalf() === encoder) codecs + (id to codec)
        else codecs - id
    }

    @JvmSynthetic
    internal fun idForZipMethod(method: Int): CodecId? = zipMethods[method]

    /** The decoder bound to ZIP [method], whether registered alone or as part of a codec. */
    @JvmSynthetic
    internal fun decoderForZipMethod(method: Int): Decoder? = zipMethods[method]?.let { decoder(it) }

    override fun toString(): String =
        "CodecRegistry(decoders=${decoders.keys}, encoders=${encoders.keys}, zipMethods=$zipMethods, methods=${methods.keys.map { it.replace('\u0000', ':') }})"

    /** Built-in defaults; deriving a registry never mutates these bindings. */
    public companion object {
        /** No codecs and no ZIP bindings. Build a registry for a fixed set of methods from here. */
        @JvmField
        public val EMPTY: CodecRegistry = CodecRegistry(emptyMap(), emptyMap(), emptyMap(), emptyMap())

        /**
         * Built-in engines and known ZIP wire mappings. STORE (0), DEFLATE (8),
         * DEFLATE64 (9), BZIP2 (12), LZMA (14), ZSTD (93), XZ (95) and PPMD (98) are all available,
         * and so is every 7z coder and SquashFS compressor the built-in readers know.
         */
        @JvmField
        public val DEFAULT: CodecRegistry = listOf(
            Codecs.STORE, Codecs.DEFLATE, Codecs.DEFLATE64, Codecs.BZIP2, Codecs.LZMA, Codecs.LZMA2, Codecs.XZ,
            Codecs.LZIP, Codecs.ZSTD, Codecs.BROTLI, Codecs.PPMD, Codecs.GZIP, Codecs.ZLIB, Codecs.LZ4, Codecs.SNAPPY,
            Codecs.SNAPPY_FRAMED, Codecs.LZW, Codecs.PACKBITS, Codecs.PALMDOC, Codecs.COMPRESS, Codecs.LZOP,
        ).fold(EMPTY) { registry, codec -> registry.with(codec) }.let {
            mapOf(0 to Codecs.STORE, 8 to Codecs.DEFLATE, 9 to Codecs.DEFLATE64, 12 to Codecs.BZIP2,
                14 to Codecs.LZMA, 93 to Codecs.ZSTD, 95 to Codecs.XZ, 98 to Codecs.PPMD)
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
        @JvmSynthetic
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
}

/** A built-in codec made of a separate decoder object and encoder object. */
internal interface BuiltinCodec {
    val decoding: Decoder
    val encoding: Encoder
}

internal fun Codec.decodingHalf(): Decoder = (this as? BuiltinCodec)?.decoding ?: this
internal fun Codec.encodingHalf(): Encoder = (this as? BuiltinCodec)?.encoding ?: this
