package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic
import kotlin.jvm.JvmSynthetic

/** A read-only format probe, free to inspect any source offset. Never closes or retains the source. */
public fun interface FormatMatcher {
    /**
     * Test a candidate; return false for insufficient input. Validate ranges before
     * reading. A match is not full archive validation, and decoding belongs in the reader.
     * @throws ArchiveException if probing the source fails; failures propagate rather than becoming nonmatches.
     */
    @Throws(ArchiveException::class)
    public fun matches(source: RandomAccessSource): Boolean
}

/**
 * A format probe that looks first at the start of the input. A registry reads the header once
 * and gives it to every header matcher, so a registry of many formats reads the start of the
 * source once.
 */
public fun interface HeaderMatcher {
    /**
     * Test a candidate from [header], which holds the first 512 bytes of [source], or all of it
     * when it is shorter. A matcher may read [source] further, as ISO 9660's does for its
     * signature at byte 32769. Return false for insufficient input.
     * @throws ArchiveException if probing the source fails.
     */
    @Throws(ArchiveException::class)
    public fun matches(header: ByteArray, source: RandomAccessSource): Boolean
}

/** Factory for a registered format. Callback instances may be shared between registries. */
public fun interface FormatReaderFactory {
    /**
     * Return a reader with the descriptor's format, enforcing [options]. Ownership
     * transfers to the returned reader on success. Do not close [source] on failure;
     * the caller still owns it. Readers must release the source when closed.
     * @throws ArchiveException if the format cannot be opened or its policy is exceeded.
     */
    @Throws(ArchiveException::class)
    public fun open(source: RandomAccessSource, options: ArchiveOpenOptions): ArchiveReader
}

/**
 * Immutable format description for [FormatRegistry]. Detection and opening
 * callbacks are shared, not copied; they must document any synchronization they need.
 * Opening goes through [io.github.yuroyami.archivekodec.ArchiveKodec.open], which
 * supplies the selected options.
 *
 * A descriptor is one of three kinds:
 * - a container, which opens a reader: the public constructors and [byHeader];
 * - a compression [layer], which [io.github.yuroyami.archivekodec.ArchiveKodec.open] decodes
 *   before it opens the archive inside;
 * - a recognized format with no reader, which detection names and opening refuses.
 *
 * A descriptor can also carry a [fallback] probe, which a registry tries only after no
 * descriptor matched by its header. ZIP's finds the end of central directory of a ZIP that
 * starts with other data, such as a self-extracting archive.
 *
 * @throws IllegalArgumentException if [id] is the reserved UNKNOWN sentinel.
 */
public class FormatSpec private constructor(
    /** Format returned by this descriptor's reader. */
    public val id: ArchiveFormat,
    private val matcher: FormatMatcher?,
    private val header: HeaderMatcher?,
    private val factory: FormatReaderFactory?,
    /** The codec that removes this compression layer, or null when this is not a layer. */
    public val layer: CodecId?,
    /** The probe a registry tries after every header probe failed, or null. */
    public val fallback: FormatMatcher?,
) {
    /**
     * Describe a custom format by its probe and reader factory.
     * @throws IllegalArgumentException if [id] is [ArchiveFormat.UNKNOWN].
     */
    @Throws(IllegalArgumentException::class)
    public constructor(id: ArchiveFormat, matches: FormatMatcher, open: FormatReaderFactory) :
        this(checked(id), matches, null, open, null, null)

    /**
     * Describe a custom format by its probe and reader factory.
     * @throws IllegalArgumentException if [id] is not a valid identifier or is `unknown`.
     */
    @Throws(IllegalArgumentException::class)
    public constructor(id: String, matches: FormatMatcher, open: FormatReaderFactory) :
        this(ArchiveFormat(id), matches, open)

    /** A copy of this descriptor with [fallback] as its fallback probe. */
    public fun withFallback(fallback: FormatMatcher): FormatSpec =
        FormatSpec(id, matcher, header, factory, layer, fallback)

    /**
     * This descriptor with a factory that gives the reader [codecs] when the options give none,
     * so a registry can read every method it has a codec for, not only the format's own.
     * `Formats.REGISTRY` gives ZIP and 7z the umbrella's `Codecs.REGISTRY` this way.
     * A descriptor without a reader is returned unchanged.
     */
    public fun withDefaultCodecs(codecs: CodecRegistry): FormatSpec = FormatSpec(id, matcher, header,
        factory?.let { open -> FormatReaderFactory { source, options -> open.open(source, if (options.codecs == null) options.copy { this.codecs = codecs } else options) } },
        layer, fallback)

    /** Whether this format detects [source]; [header] gives its first bytes, read once for every format tried. */
    @JvmSynthetic
    public fun matches(header: () -> ByteArray, source: RandomAccessSource): Boolean = when {
        matcher != null -> matcher.matches(source)
        this.header != null -> this.header.matches(header(), source)
        else -> false
    }

    /**
     * Open [source] with this format's reader.
     * @throws ArchiveUnsupportedException if the descriptor has no reader.
     * @throws ArchiveException if the reader cannot open [source].
     */
    @Throws(ArchiveException::class)
    @JvmSynthetic
    public fun open(source: RandomAccessSource, options: ArchiveOpenOptions): ArchiveReader =
        factory?.open(source, options) ?: throw ArchiveUnsupportedException("no container reader for $id", offset = 0)

    override fun toString(): String = "FormatSpec(id=${id.name})"

    /** Factories for header-matched containers, compression layers and reader-less formats. */
    public companion object {
        /**
         * A container recognized by [matches] from its header, opened by [open].
         * @throws IllegalArgumentException if [id] is [ArchiveFormat.UNKNOWN].
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public fun byHeader(id: ArchiveFormat, matches: HeaderMatcher, open: FormatReaderFactory): FormatSpec =
            FormatSpec(checked(id), null, matches, open, null, null)

        /**
         * A compression layer recognized by [matches] and removed by the decoder for [codec]:
         * the one in [ArchiveOpenOptions.codecs] when it has one, or else the built-in one.
         * @throws IllegalArgumentException if [id] is [ArchiveFormat.UNKNOWN].
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public fun layer(id: ArchiveFormat, matches: HeaderMatcher, codec: CodecId): FormatSpec =
            FormatSpec(checked(id), null, matches, null, codec, null)

        /**
         * A format that detection names but that has no reader, such as a raw zlib stream.
         * Opening one throws [ArchiveUnsupportedException].
         * @throws IllegalArgumentException if [id] is [ArchiveFormat.UNKNOWN].
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public fun recognized(id: ArchiveFormat, matches: HeaderMatcher): FormatSpec =
            FormatSpec(checked(id), null, matches, null, null, null)

        private fun checked(id: ArchiveFormat): ArchiveFormat {
            require(id != ArchiveFormat.UNKNOWN) { "UNKNOWN is reserved for unrecognized input" }
            return id
        }
    }
}
