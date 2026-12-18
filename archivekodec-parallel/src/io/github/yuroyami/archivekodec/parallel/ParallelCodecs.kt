package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncodedChunk
import io.github.yuroyami.archivekodec.codec.IndependentChunks
import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Compression and decompression that work on several pieces of the input at once, where the
 * format makes the pieces independent.
 *
 * [compress] gives the bytes the codec's encoder session writes for the same input and
 * options, byte for byte: the sessions of zstd, LZ4, lzip and LZNT1 write one frame or member
 * per chunk, and xz one block per chunk, so those chunks are encoded at once. Other codecs run
 * their session on one thread.
 *
 * [decompress] decodes zstd frames and xz blocks at once when every one declares its size
 * (zstd frames as ArchiveKodec and the `zstd` tool write them, and every xz block through its
 * index). The declared sizes are checked against the limits before anything is decoded, and
 * each piece must then give exactly its size. Other streams are decoded on one thread.
 *
 * At most [parallelism] pieces are in work at a time, which bounds the memory beyond the
 * input and the output. On JavaScript and Wasm, [Dispatchers.Default] is one thread: the work
 * is the same and the result too, without the speed.
 */
public object ParallelCodecs {
    /** Pieces in work at a time by default. */
    public const val DEFAULT_PARALLELISM: Int = 8

    /**
     * [data] compressed with [codec], with [options] when given: the bytes its encoder session
     * writes for [data] written at once and finished.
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
     * @throws ArchiveFormatException if [data] is malformed, or a piece does not give its declared size.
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
        val splitter = codec as? SplittableDecoder
        val parts = splitter?.parts(data)
        if (parts == null || parts.size < 2) return withContext(dispatcher) { codec.decompress(data, limits) }
        // Every declared size, checked as the one-thread decoder checks its output, before any work.
        var total = 0L
        for (part in parts) {
            if (part.decodedSize < 0 || part.decodedSize > Long.MAX_VALUE - total) {
                throw ArchiveFormatException("${codec.id}: declared sizes overflow", part.start.toLong())
            }
            total += part.decodedSize
        }
        limits.checkOutputSize(total)
        limits.checkRatio(data.size.toLong(), total)
        if (total > Int.MAX_VALUE - 8) throw ArchiveSizeException("decompressed output of $total bytes exceeds one ByteArray")
        val out = ByteArray(total.toInt())
        val offsets = LongArray(parts.size)
        for (i in 1 until parts.size) offsets[i] = offsets[i - 1] + parts[i - 1].decodedSize
        val permits = Semaphore(parallelism)
        coroutineScope {
            parts.mapIndexed { index, part ->
                async(dispatcher) {
                    permits.withPermit {
                        // A part may give its declared size and no more; the total ratio is checked above.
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
}
