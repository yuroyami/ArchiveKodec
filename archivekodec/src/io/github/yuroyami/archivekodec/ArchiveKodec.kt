package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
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
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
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

    /** Detect the format of a header buffer. */
    @JvmStatic
    public fun sniff(header: ByteArray): ArchiveFormat =
        Formats.REGISTRY.sniff(ByteArrayRandomAccessSource(header))?.id ?: ArchiveFormat.UNKNOWN

    /**
     * Detect the format of a seekable source. Reads up to the first 512 bytes, plus the
     * 5-byte ISO 9660 signature at byte 32769 when that header looks like a system area.
     *
     * @throws ArchiveFormatException if the source reports an invalid size, premature EOF or invalid read count.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(source: RandomAccessSource): ArchiveFormat = sniff(source, Formats.REGISTRY)

    /**
     * Detect with [formats], including custom probes beyond the built-in header.
     * The full supplied buffer is available to probes; no source ownership transfers.
     * @throws ArchiveException if a custom probe fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(header: ByteArray, formats: FormatRegistry): ArchiveFormat =
        sniff(ByteArrayRandomAccessSource(header), formats)

    /**
     * Detect with an immutable registry without opening or closing [source].
     * @throws ArchiveException if a probe or source read fails.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(source: RandomAccessSource, formats: FormatRegistry): ArchiveFormat =
        formats.sniff(source)?.id ?: ArchiveFormat.UNKNOWN

    /** The codec in the immutable default registry for [id], or null if unavailable. */
    @JvmStatic
    public fun codec(id: CodecId): Codec? = Codecs.byId(id)

    /**
     * The registered codec for a compressed-stream [format], or null for containers
     * and unavailable formats. [ArchiveFormat.SNAPPY] means framed Snappy.
     */
    @JvmStatic
    public fun codec(format: ArchiveFormat): Codec? = Codecs.byFormat(format)

    /**
     * Look up a [CodecId.displayName], ignoring case; null if unknown or unavailable.
     * These are codec names, not HTTP aliases: `deflate` is raw DEFLATE and `snappy`
     * is raw Snappy. Use `zlib` and `snappy-framed` for their respective framing.
     */
    @JvmStatic
    public fun codec(name: String): Codec? = Codecs.byName(name)

    /** Codec ids available right now. */
    @JvmStatic
    public val codecs: List<CodecId> get() = Codecs.implemented

    /** Identity codec: returns the input bytes unchanged. */
    @JvmStatic
    public val store: Codec get() = Codecs.STORE
    /** Raw DEFLATE codec, without gzip or zlib framing. */
    @JvmStatic
    public val deflate: Codec get() = Codecs.DEFLATE
    /** Raw Deflate64 codec, ZIP method 9. */
    @JvmStatic
    public val deflate64: Codec get() = Codecs.DEFLATE64
    /** bzip2 codec; decoding accepts concatenated streams. */
    @JvmStatic
    public val bzip2: Codec get() = Codecs.BZIP2
    /** `.lzma` ("LZMA alone") codec. */
    @JvmStatic
    public val lzma: Codec get() = Codecs.LZMA
    /** Raw LZMA2 codec. */
    @JvmStatic
    public val lzma2: Codec get() = Codecs.LZMA2
    /** .xz codec; decoding accepts concatenated streams. */
    @JvmStatic
    public val xz: Codec get() = Codecs.XZ
    /** Zstandard codec; decoding accepts concatenated and skippable frames. */
    @JvmStatic
    public val zstd: Codec get() = Codecs.ZSTD
    /** Brotli codec (RFC 7932). Brotli has no magic bytes, so [decompress] cannot sniff it. */
    @JvmStatic
    public val brotli: Codec get() = Codecs.BROTLI
    /** PPMd var.I codec in ZIP method 98 framing. */
    @JvmStatic
    public val ppmd: Codec get() = Codecs.PPMD
    /** Gzip encoder and decoder; decoding also accepts one zlib stream. */
    @JvmStatic
    public val gzip: Codec get() = Codecs.GZIP
    /** Zlib codec with RFC 1950 framing and Adler-32 integrity checks. */
    @JvmStatic
    public val zlib: Codec get() = Codecs.ZLIB
    /** LZ4 frame encoder and decoder. */
    @JvmStatic
    public val lz4: Codec get() = Codecs.LZ4
    /** Raw Snappy block encoder and decoder, without stream framing. */
    @JvmStatic
    public val snappy: Codec get() = Codecs.SNAPPY
    /** Standard Snappy framed-stream encoder and decoder. */
    @JvmStatic
    public val snappyFramed: Codec get() = Codecs.SNAPPY_FRAMED
    /** LZW codec in the form of PDF and TIFF; [io.github.yuroyami.archivekodec.codec.lzw.Lzw] has the GIF form. */
    @JvmStatic
    public val lzw: Codec get() = Codecs.LZW
    /** PackBits codec, as TIFF uses it; [io.github.yuroyami.archivekodec.codec.packbits.PackBits] has PDF's variant. */
    @JvmStatic
    public val packBits: Codec get() = Codecs.PACKBITS
    /** PalmDOC codec of PalmDOC and MOBI text records. */
    @JvmStatic
    public val palmDoc: Codec get() = Codecs.PALMDOC

    /**
     * Detect and decode one supported compressed stream with [ArchiveLimits.DEFAULT].
     * @throws ArchiveException for the format, integrity, unsupported-codec and limit failures documented by [decompress].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decompress(bytes: ByteArray): ByteArray = decompress(bytes, ArchiveLimits.DEFAULT)

    /**
     * Sniff [bytes] and decode gzip, zlib, bzip2, xz, lzip, Unix compress, lzop, zstd, LZ4 or
     * framed Snappy under [limits].
     * Only one framing layer is decoded; concatenated members follow the codec's
     * rules. Raw DEFLATE, raw Snappy, LZMA and brotli cannot be reliably sniffed and
     * need an explicit codec. Unsupported errors name the detected format.
     *
     * @throws ArchiveUnsupportedException if the format has no implemented stream decoder (including UNKNOWN and containers), or decoding needs an unsupported feature or dictionary.
     * @throws ArchiveFormatException for malformed framing, inconsistent sizes or failed integrity checks.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding exceeds [limits].
     * @throws ArchiveSizeException if the output cannot fit in a ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decompress(bytes: ByteArray, limits: ArchiveLimits): ByteArray {
        val format = sniff(bytes)
        val decoder = codec(format) ?: throw ArchiveUnsupportedException("no stream decoder for $format", offset = 0)
        return decoder.decompress(bytes, limits)
    }

    /**
     * Open archive [bytes], removing at most one compression layer with [ArchiveLimits.DEFAULT].
     * Plain archive bytes are borrowed without copying; keep them unchanged until
     * the returned reader closes. A compression layer is removed as [open] with a source
     * describes: decoded to a snapshot, or read forward from the borrowed bytes.
     * @throws ArchiveException for the detection, compression-layer, unsupported-format and limit failures documented by [open].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray): ArchiveReader = open(bytes, ArchiveLimits.DEFAULT)

    /**
     * Open archive [bytes] with [limits] for decoding a compression layer, listing and each read.
     * Plain bytes are borrowed unchanged until close; a decoded compression layer is a snapshot.
     * @throws ArchiveException for the detection, compression-layer, unsupported-format and limit failures documented by [open].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray, limits: ArchiveLimits): ArchiveReader =
        openBytes(bytes, Formats.REGISTRY, null, options(null, limits))

    /**
     * Open archive [bytes] with explicit filename decoding and default limits.
     * Plain bytes are borrowed unchanged until close; a decoded compression layer is a snapshot.
     * @throws ArchiveException for the detection, compression-layer, unsupported-format and limit failures documented by [open].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray, nameDecoder: ArchiveNameDecoder): ArchiveReader =
        open(bytes, nameDecoder, ArchiveLimits.DEFAULT)

    /**
     * Open archive [bytes] with explicit names and [limits]. Decoding a compression layer, listing
     * and each entry read enforce the same policy separately, without a cumulative
     * budget. Plain bytes are borrowed until close; a decoded compression layer is a snapshot.
     * @throws ArchiveFormatException if the archive is unrecognized or a compression layer's framing or integrity is invalid.
     * @throws ArchiveUnsupportedException if a compression layer uses an unsupported feature or the recognized format has no container reader, including a second compression layer.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding the compression layer exceeds [limits].
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(bytes: ByteArray, nameDecoder: ArchiveNameDecoder, limits: ArchiveLimits): ArchiveReader =
        openBytes(bytes, Formats.REGISTRY, null, options(nameDecoder, limits))

    /**
     * Open a container reader for a seekable [source], dispatching on the sniffed
     * format. One compression layer (gzip, bzip2, xz, lzip, Unix compress, lzop, zstd, an LZ4 frame or framed Snappy) is
     * removed; a second layer, zlib, raw DEFLATE, LZMA and brotli are not. A layer that decodes
     * to at most 8 MiB, or that holds anything but a TAR or cpio archive, is decoded whole
     * and its archive opened over that snapshot. A larger TAR or cpio is read forward instead,
     * with memory near the decoder's window: the layer is decoded again for each pass, which is
     * one to list the entries, one for each `read` up to its entry, and one for each `readEach`
     * (plus one for each hard link it reads). Its listing is read while opening, so a damaged
     * layer fails the open either way. A TAR with sparse members is decoded whole, since only
     * the random-access reader reads them.
     * An unknown header falls back to a bounded ZIP footer search, allowing
     * prepended launchers. Known header formats retain priority over that footer.
     * Ownership transfers to the returned reader. If detection or opening
     * throws, the caller still owns [source] and must close it.
     * Errors from decoding a compression layer refer to compressed-input offsets; reader offsets refer
     * to the unwrapped archive. Plain source opening preserves source offsets.
     *
     * @throws ArchiveFormatException if the format is unrecognized, source ranges are invalid, or a compression layer's framing or integrity is invalid.
     * @throws ArchiveUnsupportedException if a compression layer uses an unsupported feature or the recognized format has no container reader.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding the compression layer exceeds the default policy.
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource): ArchiveReader = open(source, ArchiveLimits.DEFAULT)

    /**
     * Open with a policy enforced separately for decoding a compression layer, entry listing and
     * each read. Ownership transfers only on success, as in [open].
     *
     * @throws ArchiveFormatException if the format is unrecognized, source ranges are invalid, or a compression layer's framing or integrity is invalid.
     * @throws ArchiveUnsupportedException if a compression layer uses an unsupported feature or the recognized format has no container reader.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding the compression layer exceeds [limits].
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource, limits: ArchiveLimits): ArchiveReader =
        openSource(source, Formats.REGISTRY, null, options(null, limits), true)

    /**
     * Open with explicit filename decoding; ZIP Unicode metadata still takes precedence.
     *
     * @throws ArchiveFormatException if the format is unrecognized, source ranges are invalid, or a compression layer's framing or integrity is invalid.
     * @throws ArchiveUnsupportedException if a compression layer uses an unsupported feature or the recognized format has no container reader.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding the compression layer exceeds the default policy.
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder): ArchiveReader =
        open(source, nameDecoder, ArchiveLimits.DEFAULT)

    /**
     * Open with explicit filename decoding and a policy for decoding a compression layer, listing
     * and entry reads. These operations enforce the policy separately. Ownership
     * transfers only on success; close the returned reader to close [source].
     *
     * @throws ArchiveFormatException if the format is unrecognized, source ranges are invalid, or a compression layer's framing or integrity is invalid.
     * @throws ArchiveUnsupportedException if a compression layer uses an unsupported feature or the recognized format has no container reader.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding the compression layer exceeds [limits].
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun open(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder, limits: ArchiveLimits): ArchiveReader =
        openSource(source, Formats.REGISTRY, null, options(nameDecoder, limits), true)

    /**
     * Open using [formats] and [options]. A non-null [format] selects its identifier
     * directly and skips all probes and ZIP footer fallback. Otherwise the first
     * matching descriptor wins; no match falls back to the registered ZIP reader
     * when a valid ZIP footer is present. Failed opens retain caller ownership.
     * A built-in compression layer is unwrapped at most once, using the same registry and options inside.
     * Custom factories must enforce the supplied policy and own the source on success.
     *
     * @throws ArchiveFormatException if automatic detection finds no archive or built-in metadata is malformed.
     * @throws ArchiveUnsupportedException if the selected id is unregistered, has no reader, or needs an unsupported feature.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if wrapper decoding exceeds the policy.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data in a gzip layer.
     * @throws ArchiveSizeException if the decoded compression layer cannot fit in a ByteArray.
     * @throws ArchiveException for other detection, opening, compression-layer or source failures, including custom callback failures.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun open(
        source: RandomAccessSource, formats: FormatRegistry, format: String? = null,
        options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): ArchiveReader = openSource(source, formats, format, options, true)

    /**
     * Open bytes through a registry, or select [format] explicitly without probing.
     * Plain arrays are borrowed until close; a decoded built-in compression layer is an independent
     * snapshot. Policies, single-wrapper behavior and failures follow the source overload.
     * @throws ArchiveException for detection, opening, compression-layer, policy or custom callback failures.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun open(
        bytes: ByteArray, formats: FormatRegistry, format: String? = null,
        options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): ArchiveReader = openBytes(bytes, formats, format, options)

    /**
     * Select a default-registered format directly, without sniffing or footer fallback;
     * null uses automatic detection.
     * Ownership transfers only when opening succeeds.
     * @throws ArchiveException for an unknown id or an opening, compression-layer, source or policy failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun open(
        source: RandomAccessSource, format: String?, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): ArchiveReader = open(source, Formats.REGISTRY, format, options)

    /**
     * Open borrowed archive bytes as a default-registered format, or detect when null.
     * A built-in compression layer is decoded to an independent snapshot under [options].
     * @throws ArchiveException for an unknown id or an opening, compression-layer or policy failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun open(
        bytes: ByteArray, format: String?, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): ArchiveReader = open(bytes, Formats.REGISTRY, format, options)

    private fun options(names: ArchiveNameDecoder?, policy: ArchiveLimits): ArchiveOpenOptions =
        if (names == null && policy === ArchiveLimits.DEFAULT) ArchiveOpenOptions.DEFAULT
        else ArchiveOpenOptions { nameDecoder = names; limits = policy }

    private fun select(source: RandomAccessSource, formats: FormatRegistry, format: String?, options: ArchiveOpenOptions): FormatSpec {
        if (format != null) return formats.byName(format)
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

    private fun openBytes(
        bytes: ByteArray, formats: FormatRegistry, format: String?, options: ArchiveOpenOptions,
    ): ArchiveReader {
        val source = ByteArrayRandomAccessSource(bytes)
        val spec = select(source, formats, format, options)
        if (spec.layer != null) {
            return openLayer(spec, { ByteSource.of(bytes) }, null, { bytes }, formats, options) { content ->
                openSource(ByteArrayRandomAccessSource(content), formats, null, options, false)
            }
        }
        return spec.open(source, options)
    }

    /** The decoder in [ArchiveOpenOptions.codecs] for the layer's codec, or else the built-in one. */
    private fun layerDecoder(spec: FormatSpec, options: ArchiveOpenOptions): Decoder {
        val codec = spec.layer!!
        return options.codecs?.decoder(codec) ?: Codecs.REGISTRY.decoder(codec)
            ?: throw ArchiveUnsupportedException("no decoder for ${spec.id.id}", offset = 0)
    }

    /**
     * Decoded layers up to this size are held whole and opened as a snapshot. A larger TAR or cpio
     * is read forward by a [LayeredReader]; any other format is still decoded whole. Tests lower it.
     */
    internal var layerSnapshotLimit: Int = 8 shl 20

    /**
     * Open what a compression layer holds. A first pass decodes up to [layerSnapshotLimit]; a layer
     * that ends within it opens as a snapshot through [snapshot]. Past it, a TAR or cpio opens as a
     * [LayeredReader] over fresh passes of [stream], owning [owned]; anything else, or an archive the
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
        val stop = StopPass()
        val ended = try {
            decoder.decompress(stream(), ByteSink { bytes, offset, length ->
                val room = collect - head.size
                if (length > room) {
                    head.append(bytes, offset, room)
                    throw stop
                }
                head.append(bytes, offset, length)
            }, options.limits)
            true
        } catch (error: ArchiveException) {
            if (!stoppedBy(error, stop)) throw error
            false
        }
        val decoded = head.takeByteArray()
        if (ended && decoded.size <= cap) return snapshot(decoded)
        val inner = formats.detect(ByteArrayRandomAccessSource(decoded))
        val innerFormat = when {
            inner === TarReader.FORMAT -> ArchiveFormat.TAR
            inner === CpioReader.FORMAT -> ArchiveFormat.CPIO
            else -> null
        }
        if (innerFormat != null) {
            val reader = LayeredReader(stream, owned, decoder, innerFormat, options.nameDecoder ?: ArchiveNameDecoder.UTF8, options.limits)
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

    private fun openSource(
        source: RandomAccessSource, formats: FormatRegistry, format: String?,
        options: ArchiveOpenOptions, unwrapGzip: Boolean,
    ): ArchiveReader {
        val spec = select(source, formats, format, options)
        if (spec.layer != null) {
            if (!unwrapGzip) throw ArchiveUnsupportedException("no container reader for nested ${spec.id.id.uppercase()}", offset = 0)
            return openLayer(spec, { SequentialSource(source) }, source, { source.readFullyChecked(0, source.size) }, formats, options) { content ->
                openSource(GzipContainerSource(content, source), formats, null, options, false)
            }
        }
        return spec.open(source, options)
    }

}

/** Reads a [RandomAccessSource] from its start to its end, for a decoder. */
private class SequentialSource(private val source: RandomAccessSource) : ByteSource {
    private var position = 0L

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        val size = source.size
        if (position >= size || length == 0) return if (position >= size) -1 else 0
        val n = source.read(position, into, offset, minOf(length.toLong(), size - position).toInt())
        if (n <= 0) throw ArchiveFormatException("source returned $n bytes at offset $position", position)
        position += n
        return n
    }
}

/** Holds the compressed source until its snapshot's reader closes; failed opens retain caller ownership. */
private class GzipContainerSource(bytes: ByteArray, source: RandomAccessSource) : RandomAccessSource {
    private var original: RandomAccessSource? = source
    private var snapshot: ByteArrayRandomAccessSource? = ByteArrayRandomAccessSource(bytes)

    override val size: Long get() = data.size
    private val data: ByteArrayRandomAccessSource
        get() = snapshot ?: throw ArchiveClosedException("gzip container source is closed")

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

    override fun toString(): String = "GzipContainerSource(snapshot=${snapshot ?: "closed"})"
}
