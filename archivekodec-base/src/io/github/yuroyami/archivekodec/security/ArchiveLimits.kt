package io.github.yuroyami.archivekodec.security

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Immutable decompression policy. Create one with `ArchiveLimits { ... }`, or
 * configure a [Builder] and call [Builder.build]. [copy] configures a fresh builder
 * from this policy. Results never retain the mutable builder and can be shared.
 *
 * Output and ratio checks apply during each buffered decode/read, before output
 * growth. These limits are per reader (listing) and per call (output, ratio): separate
 * calls do not add up. Pass an [ExtractionBudget] to a reader's read to cap the total
 * output of the reads that share it. Built-in readers apply [maxEntries] while listing
 * and use their policy as the default for each read. Initramfs and cpio listings, multi-volume
 * and split archives, split RAR members, DMG images, HFS+ volumes and UDF also apply [maxSegments]. No API opens archives
 * found inside other archives, so there is no nesting-depth setting.
 *
 * Every numeric setting is nonnegative. Zero permits only zero output, a zero ratio,
 * zero entries, zero segments or no up-front decoder memory respectively. [DEFAULT] preserves the default
 * values; [UNBOUNDED] raises every ceiling for trusted input.
 *
 * Public construction and copy signatures contain a builder action rather than
 * the settings themselves, so adding a setting does not replace those signatures.
 *
 * Threads: immutable; share it freely. Its `Builder` is not thread-safe (docs/threads.md).
 */
public class ArchiveLimits private constructor(builder: Builder) {
    /**
     * Output ceiling for one decode or read call, in bytes. Default 16 GiB, for a call that writes
     * to a sink. A call that returns an array also stops at the largest array, about 2 GiB, so pass
     * that call lower limits when its input is not trusted and memory is small.
     *
     * It does not cover a compression layer around an archive, as in `.tar.gz`: what the layer
     * holds is limited entry by entry, as in the plain archive, and the layer as a whole by
     * [checkSkipped].
     */
    public val maxUncompressedBytes: Long = builder.maxUncompressedBytes

    /**
     * Uncompressed/compressed ratio ceiling. Default [Int.MAX_VALUE], which turns the ratio
     * check off: zstd, brotli and bzip2 pass 100,000:1 on valid repetitive data, so
     * [maxUncompressedBytes] is the bound that protects a caller by default.
     *
     * A lower value applies to each stream or entry as a whole. A streaming decode does not
     * know the whole compressed size, so it compares the output with the input read so far, and
     * only once the output passes 256 KiB. Data that a reader decodes only to
     * reach the entry behind it has a check of its own; see [checkSkipped].
     *
     * [maxUncompressedBytes] applies to one decode/read call. Bound cumulative output across
     * reads with an [ExtractionBudget].
     */
    public val maxCompressionRatio: Int = builder.maxCompressionRatio

    /** Entry ceiling enforced while built-in readers parse their listings. Default 1,000,000. */
    public val maxEntries: Int = builder.maxEntries

    /**
     * Ceiling on the pieces a reader follows for one entry or one archive: initramfs segments
     * (trailer-only empty segments included), cpio's, the volumes a multi-volume 7z, split
     * ZIP, RAR set or CAB set may join, the parts of a split WIM and of a RAR member, the chunks
     * of a DMG partition, and the extents of an HFS+ fork and a UDF file. Default 100k.
     * Lowering it for one format lowers it for all of these.
     */
    public val maxSegments: Int = builder.maxSegments

    /**
     * Ceiling on memory a decoder allocates up front because the stream's header asks for
     * it, in bytes, checked before allocating: the PPMd model (ZIP, 7z and RAR 2.9), the RAR
     * 2.9 and RAR5 windows, the bzip2 block table (4 bytes per byte of block size, 3.6 MB at
     * level 9), an LZMA literal table whose lc + lp exceeds 4 (up to 6 MiB), and the dictionary
     * window of a streamed xz, lzip or `.lzma` decode and of a streamed zstd frame. HuffCdic
     * also bounds the decoded phrases it keeps, in all, by this limit. Listings charge to it
     * the names, paths and metadata they keep, and the directories they hold while walking a
     * tree (TAR, RPM, XAR, ISO 9660 and UDF), so a small archive cannot make a listing
     * outgrow it. Default 256 MiB, which covers every ZIP PPMd stream and 7-Zip's settings up to -mx9.
     */
    public val maxDecoderMemory: Long = builder.maxDecoderMemory

    init {
        require(maxUncompressedBytes >= 0) { "archive limits: maxUncompressedBytes must be nonnegative" }
        require(maxCompressionRatio >= 0) { "archive limits: maxCompressionRatio must be nonnegative" }
        require(maxEntries >= 0) { "archive limits: maxEntries must be nonnegative" }
        require(maxSegments >= 0) { "archive limits: maxSegments must be nonnegative" }
        require(maxDecoderMemory >= 0) { "archive limits: maxDecoderMemory must be nonnegative" }
    }

    /**
     * Mutable configuration for a single thread. Settings start at the same values
     * as [DEFAULT]. Validation is deferred until [build]; a failed build does not
     * consume the builder. Each successful build takes an independent snapshot.
     *
     * The zero-argument constructor is also usable from Java and Swift.
     */
    public class Builder public constructor() {
        /** See [ArchiveLimits.maxUncompressedBytes]. Must be nonnegative at build time. */
        public var maxUncompressedBytes: Long = 16L * 1024 * 1024 * 1024

        /** See [ArchiveLimits.maxCompressionRatio]. Must be nonnegative at build time. */
        public var maxCompressionRatio: Int = Int.MAX_VALUE

        /** See [ArchiveLimits.maxEntries]. Must be nonnegative at build time. */
        public var maxEntries: Int = 1_000_000

        /** See [ArchiveLimits.maxSegments]. Must be nonnegative at build time. */
        public var maxSegments: Int = 100_000

        /** See [ArchiveLimits.maxDecoderMemory]. Must be nonnegative at build time. */
        public var maxDecoderMemory: Long = 256L * 1024 * 1024


        internal constructor(source: ArchiveLimits) : this() {
            maxUncompressedBytes = source.maxUncompressedBytes
            maxCompressionRatio = source.maxCompressionRatio
            maxEntries = source.maxEntries
            maxSegments = source.maxSegments
            maxDecoderMemory = source.maxDecoderMemory
        }

        /**
         * Snapshot the current settings into an immutable policy.
         * @throws IllegalArgumentException if any setting is negative; the message names it.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): ArchiveLimits = ArchiveLimits(this)
    }

    /**
     * Copy this policy and apply [configure] to a fresh builder before validation.
     * Omitting the action creates an equal independent policy.
     * @throws IllegalArgumentException if a resulting setting is negative.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): ArchiveLimits =
        Builder(this).apply(configure).build()

    /** Compare all configured policy ceilings. */
    override fun equals(other: Any?): Boolean = other is ArchiveLimits &&
        maxUncompressedBytes == other.maxUncompressedBytes && maxCompressionRatio == other.maxCompressionRatio &&
        maxEntries == other.maxEntries && maxSegments == other.maxSegments &&
        maxDecoderMemory == other.maxDecoderMemory

    /** Hash the policy ceilings used by [equals]. */
    override fun hashCode(): Int {
        var result = maxUncompressedBytes.hashCode()
        result = 31 * result + maxCompressionRatio
        result = 31 * result + maxEntries
        result = 31 * result + maxSegments
        return 31 * result + maxDecoderMemory.hashCode()
    }

    /** Describe each configured policy ceiling. */
    override fun toString(): String = "ArchiveLimits(maxUncompressedBytes=$maxUncompressedBytes, " +
        "maxCompressionRatio=$maxCompressionRatio, maxEntries=$maxEntries, maxSegments=$maxSegments, " +
        "maxDecoderMemory=$maxDecoderMemory)"

    /** @throws DecompressionBombException if [bytes] exceeds [maxUncompressedBytes]. */
    @Throws(ArchiveException::class)
    public fun checkOutputSize(bytes: Long) {
        if (bytes > maxUncompressedBytes) {
            throw DecompressionBombException(
                "uncompressed output $bytes B exceeds limit $maxUncompressedBytes B",
            )
        }
    }

    /**
     * Checks a ratio whose [compressedBytes] are known in full. [Int.MAX_VALUE] allows any ratio.
     * @throws DecompressionBombException if the ratio exceeds [maxCompressionRatio].
     */
    @Throws(ArchiveException::class)
    public fun checkRatio(compressedBytes: Long, uncompressedBytes: Long) {
        if (compressedBytes <= 0 || maxCompressionRatio == Int.MAX_VALUE) return
        val quotient = uncompressedBytes / compressedBytes
        val remainder = uncompressedBytes % compressedBytes
        if (quotient > maxCompressionRatio || (quotient == maxCompressionRatio.toLong() && remainder > 0)) {
            throw DecompressionBombException(
                "compression ratio $uncompressedBytes/$compressedBytes exceeds ${maxCompressionRatio}:1",
            )
        }
    }

    /**
     * Checks the ratio of a stream that is still being read: [compressedBytes] is the input read
     * so far. Output up to 256 KiB always passes, so a repetitive start does not fail.
     * @throws DecompressionBombException if the ratio exceeds [maxCompressionRatio].
     */
    @Throws(ArchiveException::class)
    public fun checkStreamRatio(compressedBytes: Long, uncompressedBytes: Long) {
        if (uncompressedBytes > STREAM_RATIO_FLOOR) checkRatio(compressedBytes, uncompressedBytes)
    }

    /**
     * Output a reader may decode that no caller asked for, before the size of its input matters:
     * [maxUncompressedBytes], but never more than 2 GiB.
     */
    @ArchiveKodecSpi
    public val maxUnaskedBytes: Long get() = minOf(maxUncompressedBytes, UNASKED_CEILING)

    /**
     * Checks data that a reader decodes only to reach the entry behind it, such as the files
     * before it in a solid block, or a whole compression layer around an archive. The caller never
     * receives [skippedBytes], so they may pass [maxUncompressedBytes] and 2 GiB, as long as they stay
     * within 10,000 times their [compressedBytes]. This bounds the work that a small file can cause.
     * @throws DecompressionBombException if [skippedBytes] pass that bound or [maxCompressionRatio].
     */
    @Throws(ArchiveException::class)
    public fun checkSkipped(compressedBytes: Long, skippedBytes: Long) {
        checkRatio(compressedBytes, skippedBytes)
        if (skippedBytes <= maxUnaskedBytes) return
        if (skippedBytes / SKIPPED_RATIO > maxOf(compressedBytes, 1L)) {
            throw DecompressionBombException(
                "skipped output $skippedBytes B exceeds limit $maxUnaskedBytes B and $SKIPPED_RATIO times its $compressedBytes B of input",
            )
        }
    }

    /**
     * Checks the memory a decoder will hold, worked out from a header before it allocates.
     * [what] names the decoder and the field, such as "LZ4: a 4194304 B block".
     * @throws DecompressionBombException if [bytes] exceeds [maxDecoderMemory].
     */
    @Throws(ArchiveException::class)
    public fun checkDecoderMemory(bytes: Long, what: String) {
        if (bytes > maxDecoderMemory) {
            throw DecompressionBombException(
                "$what needs $bytes B, above the decoder memory limit $maxDecoderMemory B",
            )
        }
    }

    /** @throws DecompressionBombException if an entry count exceeds [maxEntries]. */
    @Throws(ArchiveException::class)
    public fun checkEntryCount(count: Int) {
        if (count > maxEntries) {
            throw DecompressionBombException("entry count $count exceeds limit $maxEntries")
        }
    }

    /** Default policies and builder-based policy construction. */
    public companion object {
        private const val STREAM_RATIO_FLOOR = 256L * 1024
        private const val SKIPPED_RATIO = 10_000L
        private const val UNASKED_CEILING = 2L * 1024 * 1024 * 1024

        /**
         * Build a policy from default settings, for example `ArchiveLimits { maxEntries = 5 }`.
         * @throws IllegalArgumentException if a configured setting is negative.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): ArchiveLimits =
            Builder().apply(configure).build()

        /**
         * Policy applied when a caller does not supply one. Bounds each call's output
         * and each reader's entry count, plus initramfs segments. It sets no [maxCompressionRatio].
         */
        @JvmField
        public val DEFAULT: ArchiveLimits = ArchiveLimits()

        /** Opt-out for trusted input: every guard relaxed to its maximum. */
        @JvmField
        public val UNBOUNDED: ArchiveLimits = ArchiveLimits {
            maxUncompressedBytes = Long.MAX_VALUE
            maxCompressionRatio = Int.MAX_VALUE
            maxEntries = Int.MAX_VALUE
            maxSegments = Int.MAX_VALUE
            maxDecoderMemory = Long.MAX_VALUE
        }
    }
}

/** Thrown when input trips a decompression-bomb guard. */
public class DecompressionBombException : ArchiveException {
    public constructor(message: String) : super(message)
    public constructor(message: String, offset: Long?, entryName: String?, cause: Throwable?) :
        super(message, cause, offset, entryName)
}
