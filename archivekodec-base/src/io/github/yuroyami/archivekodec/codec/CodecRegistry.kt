package io.github.yuroyami.archivekodec.codec

import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Immutable table of codecs, and of the methods that archive formats number or name. Start with
 * [EMPTY], or with `Codecs.REGISTRY` from the umbrella artifact, then use [with] to add or replace
 * a codec and [withMethod] to bind a format's method, without changing another reader or the
 * global defaults: `Codecs.REGISTRY.with(custom).withMethod("zip", "93", custom.id)`.
 * Pass the result in [io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions].
 *
 * Decoders and encoders are registered separately. [with] registers both halves of a [Codec];
 * [withDecoder] and [withEncoder] register one, so a registry used only for reading need not
 * hold an encoder. [byId] and [byName] return a [Codec] only while both of its halves are
 * still registered.
 *
 * Bindings are immutable snapshots, but codec instances are shared, not copied.
 * Custom implementations must keep their [Codec.id] stable and document their
 * own thread-safety. They must enforce [io.github.yuroyami.archivekodec.security.ArchiveLimits]
 * while producing output. Registration does not add a sniffer.
 *
 * Threads: immutable; share it freely (docs/threads.md).
 */
public class CodecRegistry private constructor(
    private val decoders: Map<String, Decoder>,
    private val encoders: Map<String, Encoder>,
    private val methods: Map<String, Method>,
    /** The codecs of which both halves are registered, derived from the two maps above. */
    private val codecs: Map<String, Codec>,
) {
    /** What one method of one format runs: its own [decoder] and [encoder], or those registered for [codec]. */
    private class Method(val codec: CodecId?, val decoder: MethodDecoder?, val encoder: MethodEncoder?)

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
     * Return a new registry containing [codec], replacing any implementation with the same id in
     * both directions. A method bound to that id uses the replacement. This registry stays
     * unchanged. The codec instance is shared.
     */
    public fun with(codec: Codec): CodecRegistry {
        val id = codec.id.name
        return CodecRegistry(decoders + (id to codec.decodingHalf()), encoders + (id to codec.encodingHalf()), methods, codecs + (id to codec))
    }

    /**
     * Return a new registry whose decoder for [decoder]'s id is [decoder]. A codec registered as a
     * whole for that id stops being returned by [byId], since its halves now differ.
     */
    public fun withDecoder(decoder: Decoder): CodecRegistry {
        val id = decoder.id.name
        return CodecRegistry(decoders + (id to decoder), encoders, methods, whole(id, decoder, encoders[id]))
    }

    /**
     * Return a new registry whose encoder for [encoder]'s id is [encoder]. A codec registered as a
     * whole for that id stops being returned by [byId], since its halves now differ.
     */
    public fun withEncoder(encoder: Encoder): CodecRegistry {
        val id = encoder.id.name
        return CodecRegistry(decoders, encoders + (id to encoder), methods, whole(id, decoders[id], encoder))
    }

    /**
     * Return a registry with every registration of this one and of [other]. Where both register
     * the same id or method, [other] wins.
     */
    public operator fun plus(other: CodecRegistry): CodecRegistry {
        if (other === EMPTY) return this
        if (this === EMPTY) return other
        val decoding = decoders + other.decoders
        val encoding = encoders + other.encoders
        val whole = (codecs + other.codecs).filter { (id, codec) -> decoding[id] === codec.decodingHalf() && encoding[id] === codec.encodingHalf() }
        val merged = LinkedHashMap(methods)
        for ((key, method) in other.methods) {
            val mine = merged[key]
            merged[key] = if (mine == null || method.codec != null) method
                else Method(mine.codec, method.decoder ?: mine.decoder, method.encoder ?: mine.encoder)
        }
        return CodecRegistry(decoding, encoding, merged, whole)
    }

    /**
     * Return a new registry in which [format]'s wire [method] holds a plain stream of [codec], in
     * both directions: the method runs whichever decoder and encoder are registered for that id.
     * It replaces every earlier binding of the method.
     *
     * [format] is an [io.github.yuroyami.archivekodec.archive.ArchiveFormat.name]. [method] is
     * spelt as the format's readers look it up: ZIP by its method number, `93`; 7z by its coder id
     * in lowercase hex, `030101`; SquashFS by its compressor number, `4`; CAB by `mszip`.
     */
    public fun withMethod(format: String, method: String, codec: CodecId): CodecRegistry =
        bound(format, method, Method(codec, null, null))

    /**
     * Return a new registry in which [format]'s wire [method] decodes with [decoder], for a method
     * that frames its codec's stream in a way of its own. The encoder of the method stays as it was.
     */
    public fun withMethod(format: String, method: String, decoder: MethodDecoder): CodecRegistry {
        val old = methods[key(format, method)]
        return bound(format, method, Method(old?.codec, decoder, old?.encoder))
    }

    /** The decoder that [format]'s wire [method] runs, or null. Format names and methods are compared as given. */
    public fun method(format: String, method: String): MethodDecoder? =
        methods[key(format, method)]?.let { it.decoder ?: plain(it)?.let(::DecoderMethod) }

    /**
     * Return a new registry in which [format]'s wire [method] encodes with [encoder], the mirror
     * of [withMethod], spelt the same way. The decoder of the method stays as it was.
     */
    public fun withMethodEncoder(format: String, method: String, encoder: MethodEncoder): CodecRegistry {
        val old = methods[key(format, method)]
        return bound(format, method, Method(old?.codec, old?.decoder, encoder))
    }

    /** The encoder that [format]'s wire [method] runs, or null. Format names and methods are compared as given. */
    public fun methodEncoder(format: String, method: String): MethodEncoder? =
        methods[key(format, method)]?.let { it.encoder ?: it.codec?.let(::encoder)?.let(::EncoderMethod) }

    /** The id of the codec behind [format]'s wire [method], or null when nothing is bound to it. */
    public fun methodCodec(format: String, method: String): CodecId? =
        methods[key(format, method)]?.let { it.codec ?: it.decoder?.id ?: it.encoder?.id }

    /** The decoder that reads [format]'s [method] as a plain stream, or null when the method frames it. */
    @ArchiveKodecSpi
    public fun plainMethod(format: String, method: String): Decoder? = methods[key(format, method)]?.let(::plain)

    private fun plain(method: Method): Decoder? = if (method.decoder != null) null else method.codec?.let(::decoder)

    private fun bound(format: String, method: String, binding: Method): CodecRegistry =
        CodecRegistry(decoders, encoders, methods + (key(format, method) to binding), codecs)

    private fun key(format: String, method: String): String = "$format:$method"

    /** [codecs] with the entry for [id] kept only when both halves are the same codec. */
    private fun whole(id: String, decoder: Decoder?, encoder: Encoder?): Map<String, Codec> {
        val codec = codecs[id] ?: (decoder as? Codec)?.takeIf { it === encoder }
        return if (codec != null && codec.decodingHalf() === decoder && codec.encodingHalf() === encoder) codecs + (id to codec)
        else codecs - id
    }

    override fun toString(): String =
        "CodecRegistry(decoders=${decoders.keys}, encoders=${encoders.keys}, methods=${methods.keys})"

    /** The empty registry; deriving a registry never mutates it. */
    public companion object {
        /** No codecs and no methods. Build a registry for a fixed set of methods from here. */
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
