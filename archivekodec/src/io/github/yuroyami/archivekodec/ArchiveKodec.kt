package io.github.yuroyami.archivekodec

import kotlin.jvm.JvmSynthetic
import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmStatic
import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

/**
 * Top-level entry point for the library. Use it to detect an archive format, get a
 * codec by id, name or format, decode a recognized compressed stream, or open
 * bytes/a seekable source as a container reader, removing one compression layer first.
 *
 * Pure common code, `kotlin-stdlib` only. The separate `archivekodec-io` artifact adds
 * `FileRandomAccessSource`, which reads an archive from disk on demand, `extract`, and
 * adapters between kotlinx-io `RawSource`/`RawSink` and the codecs.
 *
 * Swift imports this object from the `ArchiveKodecKit` module as `ArchiveKodec.shared`.
 * The framework is not named `ArchiveKodec` because a Swift type named like its module
 * hides the module, so `ArchiveKodec.Crc32` would not resolve. On Apple platforms the
 * object also takes and returns `NSData` (Swift `Data`): see `ArchiveKodec.data`,
 * `bytes`, `compress`, `decompress`, `open` and `read` in the Apple sources.
 */
public object ArchiveKodec {

    /**
     * The version of the ArchiveKodec artifact that is running, such as `0.2.0`.
     *
     * It is copied from the publishing version in the build settings, and a build check fails
     * when the two differ. It is a property, not a `const`, so a caller compiled against one
     * release reads the value of the release it runs with.
     */
    @JvmStatic
    public val VERSION: String get() = GENERATED_VERSION

    /**
     * Name the format of [bytes], or [ArchiveFormat.UNKNOWN]. A file's first bytes are enough,
     * except for formats whose mark is further in: ISO 9660 needs 32 KiB, TAR 512 bytes.
     */
    @JvmStatic
    public fun sniff(bytes: ByteArray): ArchiveFormat = sniff(bytes, Formats.REGISTRY)

    /** Name the format of [bytes] among [formats], or [ArchiveFormat.UNKNOWN]. */
    @JvmStatic
    public fun sniff(bytes: ByteArray, formats: FormatRegistry): ArchiveFormat =
        formats.sniff(ByteArrayRandomAccessSource(bytes))?.id ?: ArchiveFormat.UNKNOWN

    /**
     * Name the format of [source], or [ArchiveFormat.UNKNOWN]. The source stays open and yours.
     * @throws ArchiveException if reading the source fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(source: RandomAccessSource): ArchiveFormat = sniff(source, Formats.REGISTRY)

    /**
     * Name the format of [source] among [formats], or [ArchiveFormat.UNKNOWN]. The source stays open and yours.
     * @throws ArchiveException if reading the source fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(source: RandomAccessSource, formats: FormatRegistry): ArchiveFormat =
        formats.sniff(source)?.id ?: ArchiveFormat.UNKNOWN

    /**
     * Decompress one compressed stream whose format is detected from its first bytes: gzip, zlib,
     * bzip2, xz, lzip, zstd, LZ4, framed Snappy, `compress` or lzop. Raw DEFLATE, LZMA and Brotli
     * have no mark to detect; use their entry in [Codecs].
     * @throws ArchiveUnsupportedException if no stream format is recognized.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if the output passes [limits].
     * @throws ArchiveFormatException for damaged data.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun decompress(bytes: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray =
        streamDecoder(bytes).decompress(bytes, limits)

    /**
     * Decompress [source] into [sink] as the array form does, without holding either whole, and
     * return the bytes written. Both stay open and yours. Output written before a failure stays written.
     * @throws ArchiveException as the array form does, or if the source or sink fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits = ArchiveLimits.DEFAULT): Long {
        val head = ByteArray(1024)
        var filled = 0
        while (filled < head.size) {
            val n = source.read(head, filled, head.size - filled)
            if (n < 0) break
            if (n == 0) throw ArchiveFormatException("the source returned 0 bytes for a read of ${head.size - filled}", filled.toLong())
            filled += n
        }
        var served = 0
        val whole = ByteSource { into, offset, length ->
            if (served == filled) source.read(into, offset, length)
            else minOf(length, filled - served).also {
                head.copyInto(into, offset, served, served + it)
                served += it
            }
        }
        return streamDecoder(head.copyOf(filled)).decompress(whole, sink, limits)
    }

    private fun streamDecoder(head: ByteArray): Decoder {
        val format = sniff(head)
        return Codecs.formatCodec(format)?.let { Codecs.REGISTRY.decoder(it) }
            ?: throw ArchiveUnsupportedException("no stream decoder for $format", offset = 0)
    }

    /**
     * Open the archive in [bytes]. Its format is detected unless [ArchiveOpenOptions.format] names
     * it. One compression layer around it, as in `.tar.gz`, is opened too. The array is borrowed
     * until the reader is closed, so do not change it.
     *
     * @throws ArchiveFormatException if no format is recognized or the metadata is damaged.
     * @throws ArchiveUnsupportedException if the named format is not registered or needs an unsupported feature.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if a compression layer passes the limits.
     * @throws ArchiveException if a custom format or codec fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray, options: ArchiveOpenOptions): ArchiveReader {
        val source = ByteArrayRandomAccessSource(bytes)
        val formats = options.formats ?: Formats.REGISTRY
        val spec = select(source, formats, options.format, options)
        if (spec.layer == null) return spec.open(source, options)
        return openLayer(spec, { ByteSource.of(bytes) }, null, { bytes }, formats, options) { content ->
            openInner(ByteArrayRandomAccessSource(content), formats, options)
        }
    }

    /**
     * Open the archive that [source] reads, as the array form does. The returned reader owns the
     * source and closes it. If opening fails, the source stays open and yours.
     *
     * A TAR or cpio inside a compression layer of more than 8 MiB is not held in memory. Reading its
     * entries in order decodes the layer once, with [ArchiveReader.read], [ArchiveReader.open] or
     * [ArchiveReader.readEach]; going back to an earlier entry decodes it from the start again. Other archives inside a layer are decoded whole, and the output
     * limit covers that array.
     *
     * @throws ArchiveException as the array form does, or if reading the source fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource, options: ArchiveOpenOptions): ArchiveReader {
        val formats = options.formats ?: Formats.REGISTRY
        val spec = select(source, formats, options.format, options)
        if (spec.layer == null) return spec.open(source, options)
        return openLayer(spec, { source.asByteSource() }, source, { source.readFullyChecked(0, source.size) }, formats, options) { content ->
            openInner(LayerSource(content, source), formats, options)
        }
    }

    /** Open the archive in [bytes] with [ArchiveOpenOptions.DEFAULT]. */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray): ArchiveReader = open(bytes, ArchiveOpenOptions.DEFAULT)

    /** Open the archive that [source] reads with [ArchiveOpenOptions.DEFAULT]. */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource): ArchiveReader = open(source, ArchiveOpenOptions.DEFAULT)

    /** Open [bytes] with options built in place: `ArchiveKodec.open(bytes) { format = ArchiveFormat.ZIP }`. */
    @Throws(ArchiveException::class)
    @JvmSynthetic
    public fun open(bytes: ByteArray, configure: ArchiveOpenOptions.Builder.() -> Unit): ArchiveReader =
        open(bytes, ArchiveOpenOptions(configure))

    /** Open [source] with options built in place: `ArchiveKodec.open(source) { password = provider }`. */
    @Throws(ArchiveException::class)
    @JvmSynthetic
    public fun open(source: RandomAccessSource, configure: ArchiveOpenOptions.Builder.() -> Unit): ArchiveReader =
        open(source, ArchiveOpenOptions(configure))

    private fun select(source: RandomAccessSource, formats: FormatRegistry, format: ArchiveFormat?, options: ArchiveOpenOptions): FormatSpec {
        if (format != null) return formats.byId(format)
            ?: throw ArchiveUnsupportedException("no registered format '$format'", offset = 0)
        val detected = formats.detect(source) ?: throw ArchiveFormatException("unrecognized archive format", 0)
        return splitZipPart(detected, source, formats, options) ?: detected
    }

    /**
     * The last part of a split ZIP archive starts wherever the split fell, possibly inside a run of
     * zeros, which detection takes for an empty TAR. Given volumes, which TAR does not read, a
     * source that starts with TAR's end record of zeros and ends in a ZIP end record is that part.
     * Without volumes, the TAR header keeps its priority over ZIP's footer search.
     */
    private fun splitZipPart(detected: FormatSpec, source: RandomAccessSource, formats: FormatRegistry, options: ArchiveOpenOptions): FormatSpec? {
        if (options.volumes == null || detected.id != ArchiveFormat.TAR || source.size <= 512) return null
        if (!source.readFully(0, 512).all { it.toInt() == 0 }) return null
        return formats.formats.firstOrNull { it.id == ArchiveFormat.ZIP && it.fallback?.matches(source) == true }
    }

    /** The decoder in [ArchiveOpenOptions.codecs] for the layer's codec, or else the built-in one. */
    private fun layerDecoder(spec: FormatSpec, options: ArchiveOpenOptions): Decoder {
        val codec = spec.layer!!
        return options.codecs?.decoder(codec) ?: Codecs.REGISTRY.decoder(codec)
            ?: throw ArchiveUnsupportedException("no decoder for ${spec.id.name}", offset = 0)
    }

    /**
     * Decoded layers up to this size are held whole and opened as a snapshot. A larger TAR or cpio
     * is read forward by a [LayeredReader]; any other format is still decoded whole. Tests lower it.
     */
    internal var layerSnapshotLimit: Int = 8 shl 20

    /**
     * Open what a compression layer holds. A first pass decodes up to [layerSnapshotLimit]; a layer
     * that ends within it opens as a snapshot through [snapshot]. Past it, a TAR or cpio opens as a
     * [LayeredReader] over [stream], owning [owned]; anything else, or an archive the
     * forward parsers refuse, decodes whole from [compressed].
     */
    private fun openLayer(
        spec: FormatSpec, stream: () -> ByteSource, owned: RandomAccessSource?, compressed: () -> ByteArray,
        formats: FormatRegistry, options: ArchiveOpenOptions, snapshot: (ByteArray) -> ArchiveReader,
    ): ArchiveReader {
        val decoder = layerDecoder(spec, options)
        val cap = layerSnapshotLimit
        // At least enough to sniff the inner format, whatever the cap.
        val collect = maxOf(cap, 1 shl 16)
        val head = ByteArrayBuilder(1 shl 16)
        val layer = decoder.source(stream(), options.limits.forLayer())
        var ended = false
        val piece = ByteArray(1 shl 16)
        while (!ended && head.size <= collect) {
            val n = layer.read(piece, 0, piece.size)
            if (n < 0) ended = true else head.append(piece, 0, n)
        }
        layer.close()
        val decoded = head.takeByteArray()
        if (ended && decoded.size <= cap) return snapshot(decoded)
        val inner = formats.detect(ByteArrayRandomAccessSource(decoded))
        val innerFormat = when {
            inner === TarReader.FORMAT -> ArchiveFormat.TAR
            inner === CpioReader.FORMAT -> ArchiveFormat.CPIO
            else -> null
        }
        if (innerFormat != null) {
            val reader = LayeredReader(stream, owned, decoder, innerFormat, options)
            val refused = try {
                // A feature only the random-access reader reads (TAR sparse members) falls back to a whole decode.
                reader.listNow()
                false
            } catch (_: ArchiveUnsupportedException) {
                true
            }
            if (!refused) return reader
        }
        return snapshot(if (ended) decoded else decoder.decompress(compressed(), options.limits))
    }

    /** Open what a compression layer held, which must be an archive and not another layer. */
    private fun openInner(source: RandomAccessSource, formats: FormatRegistry, options: ArchiveOpenOptions): ArchiveReader {
        val spec = select(source, formats, null, options)
        if (spec.layer != null) throw ArchiveUnsupportedException("no container reader for nested ${spec.id}", offset = 0)
        return spec.open(source, options)
    }
}

/** Holds the compressed source until its snapshot's reader closes; failed opens retain caller ownership. */
private class LayerSource(bytes: ByteArray, source: RandomAccessSource) : RandomAccessSource {
    private var original: RandomAccessSource? = source
    private var snapshot: ByteArrayRandomAccessSource? = ByteArrayRandomAccessSource(bytes)

    override val size: Long get() = data.size
    private val data: ByteArrayRandomAccessSource
        get() = snapshot ?: throw ArchiveClosedException("the compressed source is closed")

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int =
        data.read(offset, into, intoOffset, length)

    @Throws(ArchiveException::class)
    override fun close() {
        val closing = original ?: return
        original = null
        snapshot = null
        closing.close()
    }

    override fun toString(): String = "LayerSource(snapshot=${snapshot ?: "closed"})"
}
