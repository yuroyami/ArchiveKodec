/* Altered Kotlin translation of Mark Adler's puff, via KiteTorrent/libtorrent. */

/* puff.h
  Copyright (C) 2002-2013 Mark Adler, all rights reserved
  version 2.3, 21 Jan 2013

  This software is provided 'as-is', without any express or implied
  warranty.  In no event will the author be held liable for any damages
  arising from the use of this software.

  Permission is granted to anyone to use this software for any purpose,
  including commercial applications, and to alter it and redistribute it
  freely, subject to the following restrictions:

  1. The origin of this software must not be misrepresented; you must not
     claim that you wrote the original software. If you use this software
     in a product, an acknowledgment in the product documentation would be
     appreciated but is not required.
  2. Altered source versions must be plainly marked as such, and must not be
     misrepresented as being the original software.
  3. This notice may not be removed or altered from any source distribution.

  Mark Adler    madler@alumni.caltech.edu
 */

package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.checksum.Checksum
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.byteArrayCapacity
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.readU16Le

/**
 * Raw DEFLATE (RFC 1951) decompressor. It is a pure-Kotlin translation of Mark
 * Adler's `puff()`, the deliberately simple reference inflate that ships with zlib
 * at `contrib/puff/puff.c`.
 *
 * Differences from the C:
 *
 *  - puff writes into a caller-supplied fixed-size buffer and returns `1`
 *    ("output space exhausted") when it's too small; we grow the output array on
 *    demand within the caller’s output and ratio budgets. [ArchiveSizeException]
 *    reports a result that cannot fit in a single ByteArray.
 *
 *  - puff signals "ran past the end of input" via `setjmp`/`longjmp`; we model
 *    that non-local exit with a private [OutOfInput] throwable caught at the top
 *    of [inflate], mapping to [InflateError.DATA_DID_NOT_TERMINATE].
 *
 *  - puff's "scan only" mode (`dest == NULL`) is omitted; we always materialise
 *    the output.
 *
 * Bits are buffered in 32-bit words. Canonical codes index a primary table of up
 * to nine bits and secondary tables for longer codes. Fixed tables are shared;
 * bounded canonical decoding handles short tails and invalid/incomplete prefixes.
 * Lookahead retains the logical byte cursor for following blocks and trailers.
 *
 * This object is stateless and thread-safe; all mutable inflate state lives in the
 * private [State] created per call.
 *
 * This is a supported low-level public API for callers handling raw RFC 1951
 * streams. The registered [io.github.yuroyami.archivekodec.Codecs.DEFLATE]
 * codec provides the common [io.github.yuroyami.archivekodec.codec.Codec] interface.
 */
public object Inflate {

    // Maximums fixed by the deflate format (puff.c #defines).
    private const val MAXBITS = 15        // maximum bits in a code
    private const val MAXLCODES = 286     // maximum number of literal/length codes
    private const val MAXDCODES = 30      // maximum number of distance codes
    private const val MAXDCODES64 = 32    // Deflate64 also uses distance codes 30 and 31
    private const val MAXCODES = MAXLCODES + MAXDCODES64
    private const val FIXLCODES = 288     // number of fixed literal/length codes

    // Size base for length codes 257..285 (puff `lens[]`).
    private val LENS = shortArrayOf(
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
        35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
    )
    // Extra bits for length codes 257..285 (puff `lext[]`).
    private val LEXT = shortArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
        3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
    )
    // Offset base for distance codes 0..29 (puff `dists[]`).
    private val DISTS = shortArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
        257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145,
        8193, 12289, 16385, 24577,
    )
    // Extra bits for distance codes 0..29 (puff `dext[]`).
    private val DEXT = shortArrayOf(
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
        7, 7, 8, 8, 9, 9, 10, 10, 11, 11,
        12, 12, 13, 13,
    )
    // Deflate64 (PKWARE "enhanced deflate", ZIP method 9) differs in three places: distance
    // codes 30 and 31 reach back 64 KiB, and length code 285 means 3 plus 16 extra bits.
    private val DISTS64 = IntArray(MAXDCODES64) { if (it < 30) DISTS[it].toInt() else if (it == 30) 32769 else 49153 }
    private val DEXT64 = IntArray(MAXDCODES64) { if (it < 30) DEXT[it].toInt() else 14 }

    // Permutation of the code length codes in a dynamic block (puff `order[]`).
    private val ORDER = intArrayOf(
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
    )

    /**
     * Inflate exactly one complete raw DEFLATE stream with [ArchiveLimits.DEFAULT].
     *
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed or truncated DEFLATE data.
     * @throws ArchiveFormatException if bytes remain after the DEFLATE stream.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if an output or compression-ratio limit is exceeded.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun inflate(input: ByteArray): ByteArray = inflate(input, ArchiveLimits.DEFAULT)

    /**
     * Inflate exactly one raw DEFLATE stream. Every write checks [limits] before
     * allocating or copying. Trailing bytes are a format error; gzip/zlib framing
     * uses an internal cursor to read the following trailer separately.
     *
     * @throws InflateException on malformed or truncated DEFLATE input.
     * @throws ArchiveFormatException if bytes remain after the stream.
     * @throws ArchiveSizeException if the output cannot fit in a single ByteArray.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException
     *   if the cumulative output or whole-input compression ratio exceeds [limits].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun inflate(input: ByteArray, limits: ArchiveLimits): ByteArray = inflateChecked(input, limits, null)

    /**
     * Inflate one raw DEFLATE stream that was compressed with a preset [dictionary], such as
     * [Deflate.encode] with [DeflateOptions.dictionary]. The dictionary is history the stream
     * may refer back to; it is not part of the output and does not count against [limits].
     *
     * @throws InflateException on malformed or truncated DEFLATE input.
     * @throws ArchiveFormatException if bytes remain after the stream.
     * @throws ArchiveSizeException if the output cannot fit in a single ByteArray.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException
     *   if the output or whole-input compression ratio exceeds [limits].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun inflate(input: ByteArray, limits: ArchiveLimits, dictionary: ByteArray): ByteArray {
        val output = Output(limits, input.size)
        output.preload(dictionary)
        val end = inflateInto(input, 0, input.size, output)
        if (end != input.size) throw ArchiveFormatException("deflate: trailing bytes after stream", end.toLong())
        return output.takeByteArray()
    }

    /**
     * Inflate one raw DEFLATE stream that takes the whole of [input], under [options], and
     * report how much input it took. See the overload with a range.
     *
     * @throws InflateException on malformed or truncated DEFLATE input, unless [InflateOptions.keepPartialOutput] is set.
     * @throws ArchiveFormatException if bytes remain after the stream, unless [InflateOptions.allowTrailingData] or [InflateOptions.keepPartialOutput] is set.
     * @throws ArchiveSizeException if the output cannot fit in a single ByteArray.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException
     *   if the output or the ratio of output to input exceeds [InflateOptions.limits].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun inflate(input: ByteArray, options: InflateOptions): InflateResult = inflate(input, 0, input.size, options)

    /**
     * Inflate one raw DEFLATE stream that starts at [offset] and lies within the next [length]
     * bytes of [input], under [options]. The range is read in place, not copied.
     *
     * The result reports the bytes the stream took, so a caller can find what follows it:
     *
     * ```kotlin
     * val result = Inflate.inflate(file, dataStart, file.size - dataStart, InflateOptions { allowTrailingData = true })
     * val next = dataStart + result.inputConsumed
     * ```
     *
     * With [InflateOptions.keepPartialOutput], a damaged stream gives the output decoded
     * before the damage, and [InflateResult.error] holds the failure. The ratio limit
     * compares the output with [length], so keep the range close to the stream.
     *
     * @throws IllegalArgumentException if [offset] and [length] do not lie inside [input].
     * @throws InflateException on malformed or truncated DEFLATE input, unless [InflateOptions.keepPartialOutput] is set.
     * @throws ArchiveFormatException if bytes remain after the stream, unless [InflateOptions.allowTrailingData] or [InflateOptions.keepPartialOutput] is set.
     * @throws ArchiveSizeException if the output cannot fit in a single ByteArray.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException
     *   if the output or the ratio of output to input exceeds [InflateOptions.limits].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun inflate(input: ByteArray, offset: Int, length: Int, options: InflateOptions): InflateResult =
        platformResult(input, offset, length, options, zlib = false) ?: decodeRange(input, offset, length, options, "deflate") { output, listener ->
            options.dictionaryBytes?.let(output::preload)
            inflateInto(input, offset, offset + length, output, onBlock = listener, origin = offset)
        }

    /**
     * The platform inflater's result for [options], or null when the pure decoder must run: no
     * platform inflater, a setting it cannot honor, damage, trailing data or a limit.
     */
    internal fun platformResult(input: ByteArray, offset: Int, length: Int, options: InflateOptions, zlib: Boolean): InflateResult? {
        if (!options.usePlatformInflater || options.dictionaryBytes != null || options.onBlock != null || options.stopAfterBytes >= 0) return null
        if (offset < 0 || length < 0 || offset > input.size || length > input.size - offset) return null
        val limits = options.limits
        val sizeHint = options.sizeHint.coerceAtMost(1L shl 30).toInt()
        // The platform inflater materializes its output, so cap it by the ratio as well as the
        // size: the stream is at most [length] bytes, so more output than this always fails.
        val ratioCap = if (length > 0 && limits.maxCompressionRatio.toLong() <= Long.MAX_VALUE / length) {
            length.toLong() * limits.maxCompressionRatio
        } else {
            Long.MAX_VALUE
        }
        val result = platformInflate(input, offset, length, zlib, sizeHint, minOf(limits.maxUncompressedBytes, ratioCap)) ?: return null
        if (result.consumed != length && !options.allowTrailingData) return null
        // The ratio over the stream alone is the strictest reading; the pure decoder decides any doubt.
        try {
            limits.checkOutputSize(result.output.size.toLong())
            limits.checkRatio(result.consumed.toLong(), result.output.size.toLong())
        } catch (_: DecompressionBombException) {
            return null
        }
        return InflateResult(result.output, result.consumed, null)
    }

    /**
     * Run one decode under [options] for raw DEFLATE and zlib. [decode] fills the output and
     * returns the index after its stream. Damage is thrown, or kept as the result's error.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun decodeRange(
        input: ByteArray, offset: Int, length: Int, options: InflateOptions, format: String,
        decode: (Output, InflateBlockListener?) -> Int,
    ): InflateResult {
        require(offset >= 0 && length >= 0 && offset <= input.size && length <= input.size - offset) {
            "invalid $format slice: offset $offset, length $length, size ${input.size}"
        }
        val output = Output(
            options.limits, length, sizeHint = options.sizeHint.takeIf { it > 0 }, reserveInputSize = !options.allowTrailingData,
            stopAt = options.stopAfterBytes,
        )
        // What the listener throws must pass through, even if it is one of the decoder's own types.
        var thrownByListener: Throwable? = null
        val listener = options.onBlock?.let { hook ->
            InflateBlockListener { consumed, produced ->
                try {
                    hook.onBlock(consumed, produced)
                } catch (failure: Throwable) {
                    thrownByListener = failure
                    throw failure
                }
            }
        }
        var error: ArchiveException? = null
        var consumed: Int
        try {
            val end = decode(output, listener)
            consumed = end - offset
            if (consumed != length && !options.allowTrailingData && !output.stopped) {
                error = ArchiveFormatException("$format: trailing bytes after stream", end.toLong())
            }
        } catch (stop: StopInflate) {
            consumed = (stop.position - offset).coerceIn(0, length)
        } catch (failure: ArchiveException) {
            val damage = failure is InflateException || failure is ArchiveFormatException
            if (!options.keepPartialOutput || !damage || failure === thrownByListener) throw failure
            error = failure
            consumed = ((failure.offset ?: offset.toLong()) - offset).coerceIn(0L, length.toLong()).toInt()
        }
        if (error != null && !options.keepPartialOutput) throw error
        val stopped = output.stopped
        return InflateResult(output.takeByteArray(), consumed, error, stopped)
    }

    /** Stream one raw DEFLATE stream's output to [sink]; return the byte count. */
    internal fun inflateTo(input: ByteArray, limits: ArchiveLimits, sink: ByteSink, deflate64: Boolean = false): Long {
        val output = Output(limits, input.size, sink = sink)
        val end = inflateInto(input, 0, input.size, output, deflate64)
        if (end != input.size) throw ArchiveFormatException("deflate: trailing bytes after stream", end.toLong())
        return output.finish()
    }

    /** ZIP's authoritative size constrains writes as well as the final stream length. */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun inflateExact(input: ByteArray, limits: ArchiveLimits, expectedSize: Long, deflate64: Boolean = false): ByteArray =
        inflateChecked(input, limits, expectedSize, deflate64)

    /** Inflate one complete Deflate64 stream, the format of ZIP method 9. */
    internal fun inflate64(input: ByteArray, limits: ArchiveLimits): ByteArray = inflateChecked(input, limits, null, true)

    private fun inflateChecked(input: ByteArray, limits: ArchiveLimits, expectedSize: Long?, deflate64: Boolean = false): ByteArray {
        val output = Output(limits, input.size, expectedSize)
        val end = inflateInto(input, 0, input.size, output, deflate64)
        if (end != input.size) throw ArchiveFormatException("deflate: trailing bytes after stream", end.toLong())
        if (expectedSize != null && output.size.toLong() != expectedSize) {
            throw ArchiveFormatException("deflate: output size ${output.size} differs from expected size $expectedSize", end.toLong())
        }
        return output.takeByteArray()
    }

    /**
     * Return the first byte after the final block, including its partial final byte. With
     * [keepHistory], matches may reach everything already in [output], as MSZIP's blocks do.
     * [onBlock] runs before each block, outside the error handling, with the input count taken
     * from [origin].
     */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun inflateInto(
        input: ByteArray, offset: Int, end: Int, output: Output, deflate64: Boolean = false, keepHistory: Boolean = false,
        onBlock: InflateBlockListener? = null, origin: Int = offset,
    ): Int {
        require(offset >= 0 && end >= offset && end <= input.size) { "Invalid DEFLATE input slice" }
        val s = State(input, offset, end, output, deflate64, keepHistory)
        var last = 0
        do {
            onBlock?.onBlock(s.consumedPosition - origin, output.produced)
            try {
                last = s.bits(1)
                val type = s.bits(2)
                val err = when (type) {
                    0 -> stored(s)
                    1 -> fixed(s)
                    2 -> dynamic(s)
                    else -> InflateError.INVALID_BLOCK_TYPE.code
                }
                if (err != 0) throw InflateException(InflateError.fromPuff(err), s.consumedPosition.toLong(), null, null)
            } catch (stop: StopInflate) {
                if (stop.position < 0) stop.position = s.consumedPosition
                throw stop
            } catch (_: OutOfInput) {
                throw InflateException(InflateError.DATA_DID_NOT_TERMINATE, s.position.toLong(), null, null)
            } catch (error: InflateException) {
                if (error.offset != null) throw error
                throw InflateException(error.error, s.consumedPosition.toLong(), null, error)
            }
        } while (last == 0)
        return s.consumedPosition
    }

    /**
     * Inflate one raw DEFLATE stream read from [source] into [output], which should stream to a
     * sink. The input is read as the decoder needs it; the bytes after the stream stay in
     * [source]. The ratio limit counts the compressed bytes consumed since [origin], a stream
     * offset of [source]. Returns the stream offset after the DEFLATE stream.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun inflateFrom(
        source: io.github.yuroyami.archivekodec.codec.SourceBuffer, output: Output, deflate64: Boolean = false,
        origin: Long = source.streamPosition,
    ): Long {
        source.ensure(1)
        val s = State(source.buffer, source.position, source.end, output, deflate64, keepHistory = false, source = source)
        output.compressedProgress = { s.streamOffset - origin }
        var last = 0
        try {
            do {
                try {
                    last = s.bits(1)
                    val type = s.bits(2)
                    val err = when (type) {
                        0 -> stored(s)
                        1 -> fixed(s)
                        2 -> dynamic(s)
                        else -> InflateError.INVALID_BLOCK_TYPE.code
                    }
                    if (err != 0) throw InflateException(InflateError.fromPuff(err), s.streamOffset, null, null)
                } catch (_: OutOfInput) {
                    throw InflateException(InflateError.DATA_DID_NOT_TERMINATE, s.streamOffset, null, null)
                } catch (error: InflateException) {
                    if (error.offset != null) throw error
                    throw InflateException(error.error, s.streamOffset, null, error)
                }
            } while (last == 0)
        } finally {
            // Freeze the count rather than drop it: the output's final flush, up to the last
            // window of output, is still measured against the bytes this stream consumed.
            val consumed = s.streamOffset - origin
            output.compressedProgress = { consumed }
        }
        s.release()
        return s.streamOffset
    }

    /**
     * One DEFLATE stream read from [source], decoded into [output] a piece at a time: the pull side
     * of [inflateFrom]. [output] must be an [Output.pull], emptied by [Output.take] before each [step].
     */
    internal class Steps(
        source: io.github.yuroyami.archivekodec.codec.SourceBuffer, private val output: Output, deflate64: Boolean, private val origin: Long,
    ) {
        private val s: State
        private var last = 0
        /** The block being decoded: -1 none, 0 stored with [storedLeft] bytes to go, 1 one with codes. */
        private var block = -1
        private var storedLeft = 0

        init {
            source.ensure(1)
            s = State(source.buffer, source.position, source.end, output, deflate64, keepHistory = false, source = source)
            output.compressedProgress = { s.streamOffset - origin }
        }

        /** Decode about [PULL_STEP] more bytes; false once the stream has ended, its input handed back to the source. */
        fun step(): Boolean {
            val pauseAt = output.pullRoom()
            try {
                while (output.size < pauseAt) {
                    if (block < 0) {
                        if (last != 0) {
                            val consumed = s.streamOffset - origin
                            output.compressedProgress = { consumed }
                            s.release()
                            output.account()
                            return false
                        }
                        last = s.bits(1)
                        check(
                            when (s.bits(2)) {
                                0 -> { storedLeft = storedHeader(s); block = 0; if (storedLeft < 0) storedLeft else 0 }
                                1 -> { s.lencode = fixedLiteral; s.distcode = if (s.deflate64) fixedDistance64 else fixedDistance; block = 1; 0 }
                                2 -> { block = 1; tables(s) }
                                else -> InflateError.INVALID_BLOCK_TYPE.code
                            },
                        )
                    }
                    if (block == 0) {
                        val n = minOf(storedLeft, pauseAt - output.size)
                        if (!s.copyStored(n)) throw OutOfInput()
                        storedLeft -= n
                        if (storedLeft == 0) block = -1
                    } else {
                        val result = codes(s, s.lencode!!, s.distcode!!, pauseAt)
                        if (result != PAUSED) {
                            check(result)
                            block = -1
                        }
                    }
                }
            } catch (_: OutOfInput) {
                throw InflateException(InflateError.DATA_DID_NOT_TERMINATE, s.streamOffset, null, null)
            }
            output.account()
            return true
        }

        private fun check(code: Int) {
            if (code != 0) throw InflateException(InflateError.fromPuff(code), s.streamOffset, null, null)
        }
    }

    /**
     * Shared output across gzip members; each State still has a fresh dictionary. With a
     * [sink], output streams: all but the last [WINDOW] bytes are written to the sink as the
     * buffer fills, and [finish] writes the rest. The limits are checked before every write
     * to the sink, so it never receives more than they allow.
     */
    @ArchiveKodecSpi
    public class Output(
        private val limits: ArchiveLimits, private val compressedBytes: Int,
        private val expectedSize: Long? = null,
        sizeHint: Long? = expectedSize,
        private val sink: ByteSink? = null,
        /** False when the input may hold more than the stream, so its size says nothing about the output. */
        reserveInputSize: Boolean = true,
        /** Output bytes after which the decode stops, or -1; see [InflateOptions.stopAfterBytes]. */
        private val stopAt: Long = -1,
    ) {
        private val maximum: Int
        private val hint: Int

        /**
         * For streamed input, the compressed bytes consumed so far, which the ratio limit is
         * measured against instead of [compressedBytes], since the total is not known yet. Once
         * a stream ends it holds that stream's final count, for [finish].
         */
        public var compressedProgress: (() -> Long)? = null

        private fun compressed(): Long = compressedProgress?.invoke() ?: compressedBytes.toLong()
        private var bytes: ByteArray
        public var size: Int = 0
            private set

        init {
            if (expectedSize != null && expectedSize < 0) throw ArchiveFormatException("deflate: negative expected size $expectedSize")
            limits.checkOutputSize(0)
            limits.checkRatio(compressedBytes.toLong(), 0)
            require(stopAt < 0 || sink == null) { "a streaming output cannot stop early" }
            maximum = minOf(
                Int.MAX_VALUE.toLong(), limits.maxUncompressedBytes, expectedSize ?: Long.MAX_VALUE,
                if (compressedBytes > 0) compressedBytes.toLong() * limits.maxCompressionRatio else Long.MAX_VALUE,
                if (stopAt >= 0) maxOf(stopAt, 1) else Long.MAX_VALUE,
            ).toInt()
            hint = (sizeHint ?: 0).coerceIn(0, maximum.toLong()).toInt()
            // File-controlled sizes guide growth, but never reserve a large array
            // before any output has been decoded. Unlike expectedSize, a hint is
            // not an output bound (gzip ISIZE describes only its final member).
            // The input's own size is safe to reserve, since the input is already in
            // memory, and DEFLATE rarely shrinks data: stored and incompressible
            // streams then decode without growth copies.
            bytes = if (sink === PULL) ByteArray(4 * WINDOW)
                else if (sink != null) ByteArray(FIRST_STREAM_BUFFER)
                else ByteArray(minOf(maxOf(if (hint > 0) minOf(4096, hint) else 256, if (reserveInputSize) compressedBytes else 0), maximum))
        }

        /** Bytes of preset dictionary at the start; they are history, not output. */
        private var base = 0

        /** Streaming: output bytes already written to the sink, and where unwritten output starts. */
        private var flushed = 0L
        private var pending = 0

        /** Where the current stream's reachable history starts; a State sets it, shifts move it. */
        public var streamOrigin: Int = 0

        private var running: Checksum? = null
        private var runningFrom = 0

        /** Output bytes produced so far, written to the sink or not. */
        public val produced: Long get() = flushed + (size - pending)

        /** Start a checksum over the output that follows. */
        public fun startChecksum(checksum: Checksum) {
            running = checksum
            runningFrom = size
        }

        /** The value of the checksum started by [startChecksum], over the output since. */
        public fun checksumValue(): Long {
            val checksum = running ?: error("no checksum started")
            checksum.update(bytes, runningFrom, size - runningFrom)
            runningFrom = size
            running = null
            return checksum.value()
        }

        /** True once the output passed [stopAt]. */
        private var passedStop = false

        /** True when the decode stopped at [stopAt] or produced more than it. */
        public val stopped: Boolean get() = passedStop || (stopAt >= 0 && size - base > stopAt)

        private fun ensure(extra: Int) {
            // Every allocation is capped by all three immutable budgets. Writes
            // within that capacity need no Long arithmetic or ratio division.
            if (extra <= bytes.size - size) return
            if (sink != null) return makeRoom(extra)
            val required = size.toLong() - base + extra
            // The hard limits come first: a preview returns at most stopAt bytes, but never
            // more than the limits allow, however large stopAt is.
            val kept = if (stopAt >= 0) minOf(required, stopAt) else required
            limits.checkOutputSize(kept)
            limits.checkRatio(compressed(), kept)
            if (stopAt >= 0 && required > stopAt) {
                // Let the write that crosses the stop finish, then stop at the next one.
                val full = passedStop || size - base >= stopAt
                passedStop = true
                if (full) throw StopInflate()
                bytes = bytes.copyOf(size + extra)
                return
            }
            if (expectedSize != null && required > expectedSize) {
                throw ArchiveFormatException("deflate: output size would exceed expected size $expectedSize")
            }
            val growthMaximum = if (required <= hint) hint else maximum
            fun shifted(value: Int) = (value.toLong() + base).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val capacity = byteArrayCapacity(bytes.size, size, extra, shifted(growthMaximum), shifted(hint))
            if (capacity != bytes.size) bytes = bytes.copyOf(capacity)
        }

        /** Write output up to buffer index [upTo] to the sink, checking the limits first. */
        private fun flush(upTo: Int) {
            if (upTo <= pending) return
            val from = pending
            account(upTo)
            sink!!.write(bytes, from, upTo - from)
        }

        /** Check the limits and update the checksum for output up to buffer index [upTo]. */
        internal fun account(upTo: Int = size) {
            if (upTo <= pending) return
            val count = upTo - pending
            val total = flushed + count
            limits.checkOutputSize(total)
            if (compressedProgress != null) limits.checkStreamRatio(compressed(), total) else limits.checkRatio(compressed(), total)
            if (expectedSize != null && total > expectedSize) {
                throw ArchiveFormatException("deflate: output size would exceed expected size $expectedSize")
            }
            running?.let { checksum ->
                if (runningFrom < upTo) {
                    checksum.update(bytes, runningFrom, upTo - runningFrom)
                    runningFrom = upTo
                }
            }
            flushed = total
            pending = upTo
        }

        /** In a [pull] output, where the output not taken yet starts; it ends at [pending]. */
        private var untaken = 0

        /** Make room for one step, all earlier output having been taken; returns the size to pause at. */
        internal fun pullRoom(): Int {
            if (bytes.size - size < PULL_STEP + MAX_MATCH) makeRoom(PULL_STEP + MAX_MATCH)
            untaken = size
            return size + PULL_STEP
        }

        /** Copy up to [length] bytes of accounted output that were not taken yet. */
        internal fun take(into: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length, pending - untaken)
            if (n <= 0) return 0
            bytes.copyInto(into, offset, untaken, untaken + n)
            untaken += n
            return n
        }

        /** Streaming: write out all but the window, move the window to the front, then fit [extra]. */
        private fun makeRoom(extra: Int) {
            if (sink !== PULL && bytes.size < STREAM_BUFFER + WINDOW) {
                // A small stream never needs the whole buffer, so it grows with the output first.
                val grown = maxOf(size.toLong() + extra, bytes.size * 4L)
                bytes = bytes.copyOf(minOf(grown, (STREAM_BUFFER + WINDOW).toLong()).toInt())
                if (extra <= bytes.size - size) return
            }
            val keepFrom = maxOf(0, size - WINDOW)
            flush(keepFrom)
            if (keepFrom > 0) {
                bytes.copyInto(bytes, 0, keepFrom, size)
                size -= keepFrom
                pending = maxOf(0, pending - keepFrom)
                streamOrigin = maxOf(0, streamOrigin - keepFrom)
                runningFrom = maxOf(0, runningFrom - keepFrom)
                base = maxOf(0, base - keepFrom)
            }
            if (extra > bytes.size - size) bytes = bytes.copyOf(size + extra)
        }

        /** Streaming: write the remaining output to the sink and return the total produced. */
        public fun finish(): Long {
            flush(size)
            return produced
        }

        /** Put a preset [dictionary] before any output, as history that matches may reach. */
        public fun preload(dictionary: ByteArray) {
            check(size == 0)
            if (dictionary.size > bytes.size) bytes = dictionary.copyOf(dictionary.size + bytes.size)
            else dictionary.copyInto(bytes)
            size = dictionary.size
            base = dictionary.size
            pending = dictionary.size
        }

        /** Bytes of history before the output; the dictionary length. */
        public val history: Int get() = base

        public fun writeByte(value: Int) {
            // The room test before the call: Kotlin/Native does not inline ensure().
            if (size == bytes.size) ensure(1)
            bytes[size++] = value.toByte()
        }

        public fun copyBack(distance: Int, length: Int) {
            if (length > bytes.size - size) ensure(length)
            val output = bytes
            val end = size + length
            var source = size - distance
            if (distance >= length) {
                output.copyInto(output, size, source, source + length)
            } else if (distance == 1) {
                output.fill(output[source], size, end)
            } else if (length >= 32) {
                // Copy one whole period, then double only bytes already written: each copy is disjoint.
                output.copyInto(output, size, source, source + distance)
                var copied = distance
                while (copied < length) {
                    val count = minOf(copied, length - copied)
                    output.copyInto(output, size + copied, size, size + count)
                    copied += count
                }
            } else {
                var destination = size
                while (destination < end) output[destination++] = output[source++]
            }
            size = end
        }

        public fun copyStored(input: ByteArray, offset: Int, length: Int) {
            ensure(length)
            input.copyInto(bytes, size, offset, offset + length)
            size += length
        }

        /** Snapshot the output without giving up ownership of its storage. */
        public fun toByteArray(): ByteArray = bytes.copyOfRange(base, size)

        /** Transfer a finished buffer without retaining a mutable alias. */
        public fun takeByteArray(): ByteArray {
            val end = if (stopAt >= 0 && size - base > stopAt) base + stopAt.toInt() else size
            val result = if (base == 0 && end == bytes.size) bytes else bytes.copyOfRange(base, end)
            bytes = ByteArray(0)
            size = 0
            return result
        }

        internal companion object {
            /** An output that [Steps] fills and [take] empties. */
            fun pull(limits: ArchiveLimits): Output = Output(limits, Int.MAX_VALUE, sink = PULL, reserveInputSize = false)
        }
    }

    /** Marks an [Output.pull], whose output is taken and never written. */
    private val PULL = ByteSink { _, _, _ -> throw IllegalStateException("output is taken, not written") }

    /** The output one step of [Steps] adds before it pauses, below [WINDOW] so a step never pushes out what was not taken. */
    private const val PULL_STEP = 32 * 1024

    /** The longest match: Deflate64's code 285 with 16 extra bits. */
    private const val MAX_MATCH = 3 + 65535

    /** What [codes] returns when it stopped at its output limit inside a block. */
    private const val PAUSED = 1000

    /** Streaming keeps this much output as history: Deflate64's 64 KiB window. */
    private const val WINDOW = 65536

    /** Streaming writes to the sink in chunks of about this size. */
    private const val STREAM_BUFFER = 1 shl 20

    /** What a streaming output starts with; it grows up to [STREAM_BUFFER] and a window. */
    private const val FIRST_STREAM_BUFFER = 4 * 1024

    /** Non-local "out of input" signal, replacing puff's setjmp/longjmp. */
    private class OutOfInput : Throwable()

    /** Non-local "stop after enough output" signal; [position] is where the input was read to. */
    internal class StopInflate : Throwable() {
        var position: Int = -1
    }

    /** Per-stream input and bit cursor, with a dictionary starting at [outputStart]. */
    private class State(
        private var inBuf: ByteArray, offset: Int, private var end: Int,
        private val output: Output, val deflate64: Boolean, keepHistory: Boolean,
        /** With a source, the input window is refilled from it as it runs out. */
        private val source: io.github.yuroyami.archivekodec.codec.SourceBuffer? = null,
    ) {
        var position = offset
            private set

        /**
         * Refill the window so [need] bytes follow [position], if the input holds them. The whole
         * bytes already in [bitbuf] stay in the window too, since [alignToByte] steps back over
         * them. Returns false without a source, or when fewer than [need] bytes remain.
         */
        fun has(need: Int): Boolean {
            if (end - position >= need) return true
            val buffered = source ?: return false
            val held = bitcnt ushr 3
            buffered.position = position - held
            buffered.ensure(held + need)
            inBuf = buffered.buffer
            position = buffered.position + held
            end = buffered.end
            return end - position >= need
        }

        val streaming: Boolean get() = source != null

        /** The codes of the current block, set by [tables]. */
        var lencode: Huffman? = null
        var distcode: Huffman? = null
        val outputSize: Int get() = output.size

        /** Hand the bytes not consumed back to the source, for whatever follows the stream. */
        fun release() {
            source?.position = consumedPosition
        }

        /** Stream offset of the next byte not consumed, for errors and results. */
        val streamOffset: Long get() = (source?.base ?: 0L) + consumedPosition
        var bitbuf = 0
        var bitcnt = 0
        val consumedPosition: Int get() = position - (bitcnt ushr 3)
        init {
            // A preset dictionary counts as earlier output that matches may reach.
            output.streamOrigin = if (keepHistory) 0 else output.size - output.history
        }
        val outcnt: Int get() = output.size - output.streamOrigin
        val inAvailable: Int get() = end - position

        fun nextByte(): Int {
            if (position == end && !has(1)) throw OutOfInput()
            return inBuf[position++].toInt() and 0xff
        }

        fun rawU16(): Int {
            if (inAvailable < 2 && !has(2)) throw OutOfInput()
            val value = readU16Le(inBuf, position)
            position += 2
            return value
        }

        /** Fill without crossing the slice; a short final code may need fewer bits. */
        fun fill(need: Int) {
            while (bitcnt < need && (position < end || has(1))) {
                if (bitcnt <= 8 && inAvailable >= 4) {
                    val word = readI32Le(inBuf, position)
                    if (bitcnt == 0) {
                        bitbuf = word
                        bitcnt = 32
                        position += 4
                    } else {
                        bitbuf = bitbuf or ((word and 0xFFFFFF) shl bitcnt)
                        bitcnt += 24
                        position += 3
                    }
                } else {
                    bitbuf = bitbuf or (nextByte() shl bitcnt)
                    bitcnt += 8
                }
            }
        }

        fun drop(need: Int) {
            bitbuf = bitbuf ushr need
            bitcnt -= need
        }

        fun bits(need: Int): Int {
            if (bitcnt < need) fill(need)
            if (bitcnt < need) throw OutOfInput()
            val value = bitbuf and ((1 shl need) - 1)
            drop(need)
            return value
        }

        fun alignToByte() {
            // Discard padding in the current byte, retaining prefetched whole bytes.
            position = consumedPosition
            bitbuf = 0
            bitcnt = 0
        }

        fun writeByte(value: Int) = output.writeByte(value)
        fun copyBack(distance: Int, length: Int) = output.copyBack(distance, length)
        /** Copy [length] stored bytes, refilling the window as often as it takes; false if the input ends first. */
        fun copyStored(length: Int): Boolean {
            var remaining = length
            while (remaining > 0) {
                if (position == end && !has(1)) return false
                val n = minOf(remaining, end - position)
                output.copyStored(inBuf, position, n)
                position += n
                remaining -= n
            }
            return true
        }
    }

    private class Huffman(maxSymbols: Int) {
        val count = ShortArray(MAXBITS + 1)
        val symbol = ShortArray(maxSymbols)
        var rootBits = 0
        var table = IntArray(1)
    }

    /** The length of the stored block that starts here, or a negative error code. */
    private fun storedHeader(s: State): Int {
        s.alignToByte()
        if (!s.has(4)) throw OutOfInput()
        val len = s.rawU16()
        return if (s.rawU16() == len xor 0xffff) len else InflateError.INVALID_STORED_BLOCK_LENGTH.code
    }

    private fun stored(s: State): Int {
        s.alignToByte()

        if (!s.has(4)) return InflateError.DATA_DID_NOT_TERMINATE.code
        val len = s.rawU16()
        val nlen = s.rawU16()
        if (nlen != (len xor 0xffff)) {
            return InflateError.INVALID_STORED_BLOCK_LENGTH.code
        }

        // From an array the whole block must be there; from a source it arrives as it is copied.
        if (!s.has(minOf(len, 1)) || (!s.streaming && s.inAvailable < len)) return InflateError.DATA_DID_NOT_TERMINATE.code
        if (!s.copyStored(len)) return InflateError.DATA_DID_NOT_TERMINATE.code
        return 0
    }

    private fun decode(s: State, h: Huffman): Int {
        if (s.bitcnt < h.rootBits) s.fill(h.rootBits)
        val rootMask = (1 shl h.rootBits) - 1
        var entry = h.table[s.bitbuf and rootMask]
        if (entry < 0) {
            val pointer = -entry
            val tailBits = pointer and 15
            if (s.bitcnt < h.rootBits + tailBits) s.fill(h.rootBits + tailBits)
            entry = h.table[(pointer ushr 4) + ((s.bitbuf ushr h.rootBits) and ((1 shl tailBits) - 1))]
        }
        if (entry > 0) {
            val length = entry ushr 16
            if (length <= s.bitcnt) {
                s.drop(length)
                return entry and 0xFFFF
            }
        }
        return decodeSlow(s, h)
    }

    /** Preserve puff's bounded invalid-code and truncated-input behavior. */
    private fun decodeSlow(s: State, h: Huffman): Int {
        var code = 0
        var first = 0
        var index = 0
        for (length in 1..MAXBITS) {
            code = code or s.bits(1)
            val count = h.count[length].toInt()
            if (code - count < first) return h.symbol[index + code - first].toInt()
            index += count
            first = (first + count) shl 1
            code = code shl 1
        }
        return InflateError.INVALID_LITERAL_OR_DISTANCE_CODE.code
    }

    private fun construct(h: Huffman, length: ShortArray, n: Int): Int {
        for (len in 0..MAXBITS) h.count[len] = 0
        for (symbol in 0 until n) h.count[length[symbol].toInt()]++
        if (h.count[0].toInt() == n) return 0

        var left = 1
        for (len in 1..MAXBITS) {
            left = left shl 1
            left -= h.count[len].toInt()
            if (left < 0) return left
        }

        val offs = ShortArray(MAXBITS + 1)
        offs[1] = 0
        for (len in 1 until MAXBITS) {
            offs[len + 1] = (offs[len] + h.count[len]).toShort()
        }

        for (symbol in 0 until n) {
            val l = length[symbol].toInt()
            if (l != 0) {
                h.symbol[offs[l].toInt()] = symbol.toShort()
                offs[l]++
            }
        }
        buildLookup(h, length, n)
        return left
    }

    private fun buildLookup(h: Huffman, lengths: ShortArray, n: Int) {
        var longest = MAXBITS
        while (h.count[longest].toInt() == 0) longest--
        val rootBits = minOf(9, longest)
        val rootSize = 1 shl rootBits
        val next = IntArray(MAXBITS + 1)
        for (length in 2..MAXBITS) next[length] = (next[length - 1] + h.count[length - 1]) shl 1
        val reversed = IntArray(n)
        val widths = IntArray(if (longest > rootBits) rootSize else 0)
        for (symbol in 0 until n) {
            val length = lengths[symbol].toInt()
            if (length == 0) continue
            var code = next[length]++
            var reverse = 0
            repeat(length) {
                reverse = (reverse shl 1) or (code and 1)
                code = code ushr 1
            }
            reversed[symbol] = reverse
            if (length > rootBits) {
                val prefix = reverse and (rootSize - 1)
                widths[prefix] = maxOf(widths[prefix], length - rootBits)
            }
        }
        var size = rootSize
        for (width in widths) if (width > 0) size += 1 shl width
        val table = IntArray(size)
        var offset = rootSize
        for (prefix in widths.indices) {
            val width = widths[prefix]
            if (width > 0) {
                table[prefix] = -((offset shl 4) or width)
                offset += 1 shl width
            }
        }
        for (symbol in 0 until n) {
            val length = lengths[symbol].toInt()
            if (length == 0) continue
            val entry = (length shl 16) or symbol
            if (length <= rootBits) {
                var index = reversed[symbol]
                while (index < rootSize) {
                    table[index] = entry
                    index += 1 shl length
                }
            } else {
                val pointer = -table[reversed[symbol] and (rootSize - 1)]
                val start = pointer ushr 4
                val count = 1 shl (pointer and 15)
                var index = reversed[symbol] ushr rootBits
                while (index < count) {
                    table[start + index] = entry
                    index += 1 shl (length - rootBits)
                }
            }
        }
        h.rootBits = rootBits
        h.table = table
    }

    /** Decode one block's codes, up to its end or until the output's size reaches [pauseAt], which gives [PAUSED]. */
    private fun codes(s: State, lencode: Huffman, distcode: Huffman, pauseAt: Int = Int.MAX_VALUE): Int {
        var symbol: Int
        do {
            symbol = decode(s, lencode)
            if (symbol < 0) return symbol
            when {
                symbol < 256 -> {
                    s.writeByte(symbol)
                }
                symbol > 256 -> {
                    var sym = symbol - 257
                    if (sym >= 29) return InflateError.INVALID_LITERAL_OR_DISTANCE_CODE.code
                    // Codes without extra bits skip the call: Kotlin/Native does not inline bits().
                    val lengthExtra = LEXT[sym].toInt()
                    val len = if (sym == 28 && s.deflate64) 3 + s.bits(16)
                        else LENS[sym].toInt() + if (lengthExtra == 0) 0 else s.bits(lengthExtra)

                    sym = decode(s, distcode)
                    if (sym < 0) return sym
                    val dist = when {
                        s.deflate64 -> DISTS64[sym] + s.bits(DEXT64[sym])
                        sym >= MAXDCODES -> return InflateError.INVALID_LITERAL_OR_DISTANCE_CODE.code
                        else -> DISTS[sym].toInt() + DEXT[sym].toInt().let { if (it == 0) 0 else s.bits(it) }
                    }
                    if (dist > s.outcnt) return InflateError.DISTANCE_TOO_FAR_BACK.code
                    s.copyBack(dist, len)
                }
                // symbol == 256 -> end of block, loop terminates
            }
        } while (symbol != 256 && s.outputSize < pauseAt)
        return if (symbol == 256) 0 else PAUSED
    }

    private val fixedLiteral = Huffman(FIXLCODES).also { table ->
        val lengths = ShortArray(FIXLCODES) {
            when {
                it < 144 -> 8
                it < 256 -> 9
                it < 280 -> 7
                else -> 8
            }
        }
        construct(table, lengths, lengths.size)
    }

    private val fixedDistance = Huffman(MAXDCODES).also { table ->
        construct(table, ShortArray(MAXDCODES) { 5 }, MAXDCODES)
    }

    // Deflate64's fixed block assigns codes 30 and 31 instead of reserving them.
    private val fixedDistance64 = Huffman(MAXDCODES64).also { table ->
        construct(table, ShortArray(MAXDCODES64) { 5 }, MAXDCODES64)
    }

    private fun fixed(s: State): Int = codes(s, fixedLiteral, if (s.deflate64) fixedDistance64 else fixedDistance)

    private fun dynamic(s: State): Int {
        val err = tables(s)
        return if (err != 0) err else codes(s, s.lencode!!, s.distcode!!)
    }

    /** Read a dynamic block's code lengths and build its tables. */
    private fun tables(s: State): Int {
        val lengths = ShortArray(MAXCODES)

        val nlen = s.bits(5) + 257
        val ndist = s.bits(5) + 1
        val ncode = s.bits(4) + 4
        if (nlen > MAXLCODES || ndist > (if (s.deflate64) MAXDCODES64 else MAXDCODES)) {
            return InflateError.TOO_MANY_LENGTH_OR_DISTANCE_CODES.code
        }

        var index = 0
        while (index < ncode) {
            lengths[ORDER[index]] = s.bits(3).toShort()
            index++
        }
        while (index < 19) {
            lengths[ORDER[index]] = 0
            index++
        }

        val lencode = Huffman(MAXLCODES)
        var err = construct(lencode, lengths, 19)
        if (err != 0) return InflateError.CODE_LENGTHS_CODES_INCOMPLETE.code

        index = 0
        while (index < nlen + ndist) {
            var symbol = decode(s, lencode)
            if (symbol < 0) return symbol
            if (symbol < 16) {
                lengths[index++] = symbol.toShort()
            } else {
                var repeatLen = 0
                when (symbol) {
                    16 -> {
                        if (index == 0) return InflateError.REPEAT_LENGTHS_WITH_NO_FIRST_LENGTH.code
                        repeatLen = lengths[index - 1].toInt()
                        symbol = 3 + s.bits(2)
                    }
                    17 -> symbol = 3 + s.bits(3)
                    else -> symbol = 11 + s.bits(7)
                }
                if (index + symbol > nlen + ndist) {
                    return InflateError.REPEAT_MORE_THAN_SPECIFIED_LENGTHS.code
                }
                while (symbol-- > 0) lengths[index++] = repeatLen.toShort()
            }
        }

        if (lengths[256].toInt() == 0) return InflateError.MISSING_END_OF_BLOCK_CODE.code

        err = construct(lencode, lengths, nlen)
        if (err != 0 && (err < 0 || nlen != lencode.count[0].toInt() + lencode.count[1].toInt())) {
            return InflateError.INVALID_LITERAL_LENGTH_CODE_LENGTHS.code
        }

        val distLengths = ShortArray(MAXDCODES64)
        for (i in 0 until ndist) distLengths[i] = lengths[nlen + i]
        val distcode = Huffman(MAXDCODES64)
        err = construct(distcode, distLengths, ndist)
        if (err != 0 && (err < 0 || ndist != distcode.count[0].toInt() + distcode.count[1].toInt())) {
            return InflateError.INVALID_DISTANCE_CODE_LENGTHS.code
        }

        s.lencode = lencode
        s.distcode = distcode
        return 0
    }
}
