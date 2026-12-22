package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncodedChunk
import io.github.yuroyami.archivekodec.codec.IndependentChunks
import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.codec.StreamPart
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Compression and decompression that work on several pieces of the input at once, where the
 * format makes the pieces independent.
 *
 * [compress] cuts the input into chunks of a size the codec sets, and writes one zstd or LZ4 frame,
 * lzip member, xz block, bzip2 stream or LZNT1 chunk for each. Matches do not reach across chunks,
 * so the output is a little larger than that of [Codec.compress], and any decoder of the format reads
 * it. The output does not depend on the number of threads. Other codecs run their session on one thread.
 *
 * [decompress] decodes zstd frames and xz blocks at once when every one declares its size
 * (zstd frames written by [compress], [Codec.compress] or the `zstd` tool from a file, and every xz
 * block through its index); the declared sizes are checked against the limits before anything is decoded, and
 * each piece must then give exactly its size. It decodes bzip2 blocks at once too, found by
 * their signatures; they declare no size, so the total is checked as each block finishes, and
 * passes the limits by at most one block's maximum (46 MB) per piece in work. If any piece
 * fails, the whole stream is decoded on one thread, so the result, or the error, is the one
 * [Codec.decompress] gives. Other streams are decoded on one thread.
 *
 * At most [parallelism] pieces are in work at a time, which bounds the memory beyond the
 * input and the output: each piece's decoder holds up to [ArchiveLimits.maxDecoderMemory], so
 * a call holds up to [parallelism] times that. Lower either to hold less. On JavaScript and Wasm, [Dispatchers.Default] is one thread: the work
 * is the same and the result too, without the speed.
 */
public object ParallelCodecs {
    /** Pieces in work at a time by default. */
    public const val DEFAULT_PARALLELISM: Int = 8

    /**
     * [data] compressed with [codec] in independent chunks, with [options] when given.
     *
     * @throws IllegalArgumentException if [parallelism] is not positive, or [codec] rejects [options].
     * @throws io.github.yuroyami.archivekodec.base.ArchiveException if the codec cannot encode [data].
     */
    public suspend fun compress(
        codec: Codec,
        data: ByteArray,
        options: CodecOptions? = null,
        parallelism: Int = DEFAULT_PARALLELISM,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): ByteArray {
        require(parallelism > 0) { "parallelism must be positive, not $parallelism" }
        val collected = ByteArrayBuilder()
        val sink = ByteSink { bytes, offset, length -> collected.append(bytes, offset, length) }
        val session = if (options == null) codec.encoder(sink) else codec.encoder(sink, options)
        val chunks = session as? IndependentChunks
        if (chunks == null || data.size <= (chunks.chunkSize)) {
            // One piece at most: the session itself, on the dispatcher.
            return withContext(dispatcher) {
                session.write(data, 0, data.size)
                session.finish()
                collected.takeByteArray()
            }
        }
        val size = chunks.chunkSize
        val count = (data.size + size - 1) / size
        val permits = Semaphore(parallelism)
        val encoded: List<EncodedChunk> = coroutineScope {
            (0 until count).map { index ->
                async(dispatcher) {
                    permits.withPermit {
                        val from = index * size
                        chunks.encodeChunk(data.copyOfRange(from, minOf(data.size, from + size)))
                    }
                }
            }.awaitAll()
        }
        val start = chunks.start()
        val end = chunks.end(encoded)
        val total = start.size.toLong() + encoded.sumOf { it.bytes.size.toLong() } + end.size
        if (total > Int.MAX_VALUE - 8) throw ArchiveSizeException("compressed output of $total bytes exceeds one ByteArray")
        val out = ByteArray(total.toInt())
        start.copyInto(out, 0)
        var at = start.size
        for (chunk in encoded) {
            chunk.bytes.copyInto(out, at)
            at += chunk.bytes.size
        }
        end.copyInto(out, at)
        return out
    }

    /**
     * [data] decompressed with [codec] under [limits].
     *
     * @throws IllegalArgumentException if [parallelism] is not positive.
     * @throws ArchiveFormatException if [data] is malformed.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if the output would pass [limits].
     */
    public suspend fun decompress(
        codec: Codec,
        data: ByteArray,
        limits: ArchiveLimits = ArchiveLimits.DEFAULT,
        parallelism: Int = DEFAULT_PARALLELISM,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): ByteArray {
        require(parallelism > 0) { "parallelism must be positive, not $parallelism" }
        // Finding the parts scans the whole input, so it runs on the dispatcher as the decoding does.
        return withContext(dispatcher) { decompressParts(codec, data, limits, parallelism, dispatcher) }
    }

    private suspend fun decompressParts(
        codec: Codec, data: ByteArray, limits: ArchiveLimits, parallelism: Int, dispatcher: CoroutineDispatcher,
    ): ByteArray {
        val splitter = codec as? SplittableDecoder
        val parts = splitter?.parts(data)
        if (parts == null || parts.size < 2) return oneThread(codec, data, limits, dispatcher)
        val declared = parts.all { it.decodedSize >= 0 }
        if (declared) {
            // Every declared size, checked as the one-thread decoder checks its output, before any work.
            var total = 0L
            for (part in parts) {
                if (part.decodedSize > Long.MAX_VALUE - total) return oneThread(codec, data, limits, dispatcher)
                total += part.decodedSize
            }
            limits.checkOutputSize(total)
            limits.checkRatio(data.size.toLong(), total)
            if (total > Int.MAX_VALUE - 8) return oneThread(codec, data, limits, dispatcher)
        }
        // A part that fails, a wrong split included, sends the whole stream to the one-thread
        // decoder, which gives the same result or the same error as without this module.
        val out = try {
            if (declared) {
                declaredParts(codec, splitter, data, parts, limits, parallelism, dispatcher)
            } else {
                boundedParts(splitter, data, parts, limits, parallelism, dispatcher)
            }
        } catch (_: ArchiveException) {
            null
        }
        return out ?: oneThread(codec, data, limits, dispatcher)
    }

    private suspend fun oneThread(codec: Codec, data: ByteArray, limits: ArchiveLimits, dispatcher: CoroutineDispatcher): ByteArray =
        withContext(dispatcher) { codec.decompress(data, limits) }

    /** Parts that declare their sizes, already checked against the limits: each decodes into its place. */
    private suspend fun declaredParts(
        codec: Codec,
        splitter: SplittableDecoder,
        data: ByteArray,
        parts: List<StreamPart>,
        limits: ArchiveLimits,
        parallelism: Int,
        dispatcher: CoroutineDispatcher,
    ): ByteArray {
        val out = ByteArray(parts.sumOf { it.decodedSize }.toInt())
        val offsets = LongArray(parts.size)
        for (i in 1 until parts.size) offsets[i] = offsets[i - 1] + parts[i - 1].decodedSize
        val permits = Semaphore(parallelism)
        coroutineScope {
            parts.mapIndexed { index, part ->
                async(dispatcher) {
                    permits.withPermit {
                        // A part may give its declared size and no more; the total ratio is checked already.
                        val partLimits = limits.copy {
                            maxUncompressedBytes = part.decodedSize
                            maxCompressionRatio = Int.MAX_VALUE
                        }
                        val bytes = splitter.decodePart(data, part, partLimits)
                        if (bytes.size.toLong() != part.decodedSize) {
                            throw ArchiveFormatException(
                                "${codec.id}: a part declared ${part.decodedSize} bytes and gave ${bytes.size}", part.start.toLong(),
                            )
                        }
                        bytes.copyInto(out, offsets[index].toInt())
                    }
                }
            }.awaitAll()
        }
        return out
    }

    /**
     * Parts whose sizes the format bounds but does not declare. The running total is checked
     * against the limits as each part finishes, so the output passes them by at most the parts
     * in work at the time.
     */
    private suspend fun boundedParts(
        splitter: SplittableDecoder,
        data: ByteArray,
        parts: List<StreamPart>,
        limits: ArchiveLimits,
        parallelism: Int,
        dispatcher: CoroutineDispatcher,
    ): ByteArray {
        val results = arrayOfNulls<ByteArray>(parts.size)
        val partLimits = limits.copy { maxCompressionRatio = Int.MAX_VALUE }
        val permits = Semaphore(parallelism)
        val totalLock = Mutex()
        var total = 0L
        coroutineScope {
            parts.mapIndexed { index, part ->
                async(dispatcher) {
                    permits.withPermit {
                        val bytes = splitter.decodePart(data, part, partLimits)
                        totalLock.withLock {
                            total += bytes.size
                            limits.checkOutputSize(total)
                            limits.checkRatio(data.size.toLong(), total)
                            if (total > Int.MAX_VALUE - 8) throw ArchiveSizeException("decompressed output of $total bytes exceeds one ByteArray")
                        }
                        results[index] = bytes
                    }
                }
            }.awaitAll()
        }
        val out = ByteArray(total.toInt())
        var at = 0
        for (bytes in results) {
            bytes!!.copyInto(out, at)
            at += bytes.size
        }
        return out
    }
}
