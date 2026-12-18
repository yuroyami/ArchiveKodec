package io.github.yuroyami.archivekodec.codec

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmSynthetic
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Immutable codec and ZIP-method bindings. Start with [EMPTY], or with `Codecs.REGISTRY` from the umbrella artifact,, then use [with]
 * to add or replace codecs without changing another reader or the global defaults:
 * `val codecs = Codecs.REGISTRY.with(custom, zipMethod = 93)`.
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
 *
 * Threads: immutable; share it freely (docs/threads.md).
 */
public class CodecRegistry private constructor(
    private val codecs: Map<String, Codec>,
    private val decoders: Map<String, Decoder>,
    private val encoders: Map<String, Encoder>,
    private val zipMethods: Map<Int, CodecId>,
    private val methods: Map<String, MethodDecoder> = emptyMap(),
    private val methodEncoders: Map<String, MethodEncoder> = emptyMap(),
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
     * Return a new registry containing [codec], replacing any implementation with
     * the same id in both directions. Existing ZIP bindings for that id use the replacement,
     * including known methods whose engines were previously unavailable. An explicit
     * [zipMethod] adds or replaces that number's binding; other bindings remain.
     * This registry stays unchanged. The codec instance is shared.
     *
     * @throws IllegalArgumentException if [zipMethod] is outside `0..65535`.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun with(codec: Codec, zipMethod: Int? = null): CodecRegistry {
        require(zipMethod == null || zipMethod in 0..65535) { "ZIP method must be in 0..65535" }
        val id = codec.id.name
        return CodecRegistry(codecs + (id to codec), decoders + (id to codec.decodingHalf()), encoders + (id to codec.encodingHalf()),
            if (zipMethod == null) zipMethods else zipMethods + (zipMethod to codec.id), zipTakeover(codec.id, zipMethod),
            zipEncoderTakeover(codec.id, zipMethod))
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
            if (zipMethod == null) zipMethods else zipMethods + (zipMethod to decoder.id), zipTakeover(decoder.id, zipMethod), methodEncoders)
    }

    /**
     * Return a new registry whose encoder for [encoder]'s id is [encoder]. A codec registered as a
     * whole for that id stops being returned by [byId], since its halves now differ.
     */
    public fun withEncoder(encoder: Encoder): CodecRegistry {
        val id = encoder.id.name
        return CodecRegistry(whole(id, decoders[id], encoder), decoders, encoders + (id to encoder), zipMethods, methods,
            zipEncoderTakeover(encoder.id, null))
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
        return CodecRegistry(whole, decoding, encoding, zipMethods + other.zipMethods, methods + other.methods,
            methodEncoders + other.methodEncoders)
    }

    /**
     * Return a new registry in which [format]'s wire [method] decodes with [decoder]. The
     * built-in readers resolve their methods here first: ZIP by its method number, `14`; 7z by
     * its coder id in lowercase hex, `030101`; SquashFS by its compressor number, `4`; CAB by
     * `mszip`. A ZIP method bound here is read with this decoder, not the codec bound to the
     * method number.
     */
    public fun withMethod(format: String, method: String, decoder: MethodDecoder): CodecRegistry =
        CodecRegistry(codecs, decoders, encoders, zipMethods, methods + (key(format, method) to decoder), methodEncoders)

    /** The decoder bound to [format]'s wire [method], or null. Format ids and methods are compared as given. */
    public fun method(format: String, method: String): MethodDecoder? = methods[key(format, method)]

    /**
     * Return a new registry in which [format]'s wire [method] encodes with [encoder], the mirror
     * of [withMethod], spelt the same way: ZIP by its method number (`14`), 7z by its coder id in
     * lowercase hex. The built-in writers resolve their methods here first; a ZIP writer then
     * falls back to the encoder of the codec bound to the method number, whose stream is the
     * method's bytes. A later registration of a codec for that ZIP number, or of the same codec,
     * takes over from a ZIP binding made here.
     */
    public fun withMethodEncoder(format: String, method: String, encoder: MethodEncoder): CodecRegistry =
        CodecRegistry(codecs, decoders, encoders, zipMethods, methods, methodEncoders + (key(format, method) to encoder))

    /** The encoder bound to [format]'s wire [method], or null. Format ids and methods are compared as given. */
    public fun methodEncoder(format: String, method: String): MethodEncoder? = methodEncoders[key(format, method)]

    private fun isEmpty(): Boolean = decoders.isEmpty() && encoders.isEmpty() && zipMethods.isEmpty() && methods.isEmpty() &&
        methodEncoders.isEmpty()

    /** [methodEncoders] without the ZIP bindings that a registration of [id] (or of [zipMethod]) takes over. */
    private fun zipEncoderTakeover(id: CodecId, zipMethod: Int?): Map<String, MethodEncoder> = methodEncoders.filter { (key, encoder) ->
        !(key.startsWith("zip\u0000") && (encoder.id == id || (zipMethod != null && key == key("zip", zipMethod.toString()))))
    }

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
    public fun idForZipMethod(method: Int): CodecId? = zipMethods[method]

    /** The decoder bound to ZIP [method], whether registered alone or as part of a codec. */
    @JvmSynthetic
    public fun decoderForZipMethod(method: Int): Decoder? = zipMethods[method]?.let { decoder(it) }

    override fun toString(): String =
        "CodecRegistry(decoders=${decoders.keys}, encoders=${encoders.keys}, zipMethods=$zipMethods, methods=${methods.keys.map { it.replace('\u0000', ':') }}, " +
            "methodEncoders=${methodEncoders.keys.map { it.replace('\u0000', ':') }})"

    /** The empty registry; deriving a registry never mutates it. */
    public companion object {
        /** No codecs and no ZIP bindings. Build a registry for a fixed set of methods from here. */
        @JvmField
        public val EMPTY: CodecRegistry = CodecRegistry(emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

/** A built-in codec made of a separate decoder object and encoder object. */
@ArchiveKodecSpi public interface BuiltinCodec {
    public val decoding: Decoder
    public val encoding: Encoder
}

internal fun Codec.decodingHalf(): Decoder = (this as? BuiltinCodec)?.decoding ?: this
internal fun Codec.encodingHalf(): Encoder = (this as? BuiltinCodec)?.encoding ?: this
