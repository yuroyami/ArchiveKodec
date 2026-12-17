package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.jvm.JvmOverloads

/**
 * The volumes of a multi-volume archive joined into one [RandomAccessSource], byte after byte:
 * how a `.7z.001` set or a split ZIP is read, since their volumes are pieces of one archive cut
 * at arbitrary bytes. Formats whose volumes stand alone (RAR, CAB) read each volume through
 * the [VolumeResolver] instead, and may use [volumeStart] to place a volume's bytes.
 *
 * Every volume's size is learned when the source is built, by opening it once; afterwards at
 * most [MAX_OPEN] volumes besides the first stay open at a time, and the others are opened
 * again through the resolver when a read reaches them. [size] is the joined size, so a
 * reader's range and ratio checks count every volume.
 *
 * This source owns [first] and every volume it opens, and [close] releases them all. If
 * building fails, the volumes opened so far are closed but [first] is not: it stays the
 * caller's. Not thread-safe: serialize calls, as [RandomAccessSource] asks.
 */
public class ConcatenatedSource private constructor(
    private val first: RandomAccessSource,
    private val volumes: VolumeResolver,
    plan: Plan,
) : RandomAccessSource {
    /**
     * Join [first], volume 0, with volumes 1, 2, ... of [volumes] until it returns null: a byte
     * split such as `name.7z.001`, `name.7z.002`, ...
     *
     * @param maxVolumes the most volumes accepted; readers pass `ArchiveLimits.maxSegments`.
     * @throws DecompressionBombException if [volumes] offers more than [maxVolumes] volumes.
     * @throws ArchiveException if a volume cannot be opened or reports a negative size.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public constructor(first: RandomAccessSource, volumes: VolumeResolver, maxVolumes: Int = DEFAULT_MAX_VOLUMES) :
        this(first, volumes, probe(first, volumes, maxVolumes))

    /**
     * Join the volumes [order] lists, in that order: index 0 is [first], and the others come
     * from [volumes]. A split ZIP opened on `name.zip` joins `[1, 2, ..., 0]`.
     *
     * @throws ArchiveFormatException naming the volume when [volumes] returns null for one.
     * @throws ArchiveException if a volume cannot be opened or reports a negative size.
     * @throws IllegalArgumentException if [order] is empty or holds a negative index.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public constructor(first: RandomAccessSource, volumes: VolumeResolver, order: IntArray) :
        this(first, volumes, ordered(first, volumes, order))

    private class Plan(val indices: IntArray, val sizes: LongArray, val open: Array<RandomAccessSource?>)

    private val indices = plan.indices
    private val sizes = plan.sizes
    private val starts = LongArray(indices.size + 1).also { for (i in indices.indices) it[i + 1] = it[i] + sizes[i] }
    private val open = plan.open
    /** Positions of the open volumes other than [first], oldest first. */
    private val recent = ArrayList<Int>().also { list -> for (i in 1 until open.size) if (open[i] != null && open[i] !== first) list += i }
    private var closed = false

    /** The joined size: every volume's size added up. */
    override val size: Long = starts[indices.size]

    /** The number of volumes joined. */
    public val volumeCount: Int get() = indices.size

    /** The resolver index of the volume at [position] in the joined order. */
    public fun volumeIndex(position: Int): Int = indices[checkPosition(position)]

    /** Where the volume at [position] starts in the joined bytes. */
    public fun volumeStart(position: Int): Long = starts[checkPosition(position)]

    /** The size of the volume at [position]. */
    public fun volumeSize(position: Int): Long = sizes[checkPosition(position)]

    private fun checkPosition(position: Int): Int {
        require(position in indices.indices) { "volume position $position is not in 0 until ${indices.size}" }
        return position
    }

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        if (closed) throw ArchiveClosedException("joined volumes are closed")
        if (offset < 0) throw ArchiveFormatException("negative source offset $offset", offset)
        require(intoOffset >= 0 && length >= 0 && intoOffset <= into.size && length <= into.size - intoOffset) {
            "invalid destination slice: offset $intoOffset, length $length, size ${into.size}"
        }
        if (length == 0) return 0
        if (offset >= size) return -1
        var done = 0
        var at = offset
        var position = positionOf(at)
        while (done < length && at < size) {
            while (at >= starts[position + 1]) position++
            val inVolume = at - starts[position]
            val n = minOf((sizes[position] - inVolume), (length - done).toLong()).toInt()
            val source = volumeAt(position)
            val got = source.read(inVolume, into, intoOffset + done, n)
            if (got <= 0 || got > n) {
                throw ArchiveFormatException("${volumes.name(indices[position])} ended at $inVolume, before its size ${sizes[position]}", at)
            }
            done += got
            at += got
            if (got < n) break
        }
        return done
    }

    /** The position of the volume holding [offset], which is below [size]. */
    private fun positionOf(offset: Long): Int {
        var lo = 0
        var hi = indices.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        // Skip empty volumes that start at the same offset.
        while (lo < indices.size - 1 && starts[lo + 1] <= offset) lo++
        return lo
    }

    private fun volumeAt(position: Int): RandomAccessSource {
        open[position]?.let { source ->
            if (source !== first) { recent.remove(position); recent += position }
            return source
        }
        val index = indices[position]
        val source = volumes.volume(index)
            ?: throw ArchiveFormatException("${volumes.name(index)} is missing (volume $index)", starts[position])
        if (source.size != sizes[position]) {
            source.close()
            throw ArchiveFormatException("${volumes.name(index)} changed size from ${sizes[position]} to ${source.size}", starts[position])
        }
        if (recent.size >= MAX_OPEN) {
            val oldest = recent.removeAt(0)
            val evicted = open[oldest]
            open[oldest] = null
            evicted?.close()
        }
        open[position] = source
        recent += position
        return source
    }

    /** Close [first] and every open volume. Later reads throw [ArchiveClosedException]. */
    @Throws(ArchiveException::class)
    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        for (i in open.indices) {
            val source = open[i] ?: continue
            open[i] = null
            if (source === first) continue
            try { source.close() } catch (error: Throwable) { if (failure == null) failure = error }
        }
        recent.clear()
        try { first.close() } catch (error: Throwable) { if (failure == null) failure = error }
        failure?.let { throw it }
    }

    /** Describe the volumes without reading them. */
    override fun toString(): String = "ConcatenatedSource(volumes=${indices.size}, size=$size${if (closed) ", closed" else ""})"

    /** Limits of joining. */
    public companion object {
        /** Volumes kept open at once besides the first. */
        public const val MAX_OPEN: Int = 8

        /** The default ceiling on volumes, matching `ArchiveLimits.DEFAULT.maxSegments`. */
        public const val DEFAULT_MAX_VOLUMES: Int = 100_000

        private fun probe(first: RandomAccessSource, volumes: VolumeResolver, maxVolumes: Int): Plan {
            val indices = ArrayList<Int>()
            val sizes = ArrayList<Long>()
            val open = ArrayList<RandomAccessSource?>()
            var total = 0L
            fun add(index: Int, source: RandomAccessSource, keep: Boolean) {
                val size = source.size
                if (size < 0 || size > Long.MAX_VALUE - total) {
                    if (source !== first) source.close()
                    throw ArchiveFormatException("${volumes.name(index)} has an invalid size $size", total)
                }
                total += size
                indices += index
                sizes += size
                open += if (keep) source else null
                if (!keep) source.close()
            }
            try {
                add(0, first, true)
                var index = 1
                while (true) {
                    val source = volumes.volume(index) ?: break
                    if (index >= maxVolumes) {
                        source.close()
                        throw DecompressionBombException("volume count exceeds limit $maxVolumes")
                    }
                    add(index, source, index <= MAX_OPEN)
                    index++
                }
            } catch (error: Throwable) {
                for (source in open) if (source != null && source !== first) runCatching { source.close() }
                throw error
            }
            return Plan(indices.toIntArray(), sizes.toLongArray(), open.toTypedArray())
        }

        private fun ordered(first: RandomAccessSource, volumes: VolumeResolver, order: IntArray): Plan {
            require(order.isNotEmpty()) { "no volumes to join" }
            require(order.all { it >= 0 }) { "volume indices must not be negative" }
            val sizes = LongArray(order.size)
            val open = arrayOfNulls<RandomAccessSource>(order.size)
            var total = 0L
            var kept = 0
            try {
                for ((position, index) in order.withIndex()) {
                    val source = if (index == 0) first else volumes.volume(index)
                        ?: throw ArchiveFormatException("${volumes.name(index)} is missing (volume $index)", total)
                    val size = source.size
                    if (size < 0 || size > Long.MAX_VALUE - total) {
                        if (source !== first) source.close()
                        throw ArchiveFormatException("${volumes.name(index)} has an invalid size $size", total)
                    }
                    sizes[position] = size
                    total += size
                    if (source === first || kept < MAX_OPEN) {
                        open[position] = source
                        if (source !== first) kept++
                    } else {
                        source.close()
                    }
                }
            } catch (error: Throwable) {
                for (source in open) if (source != null && source !== first) runCatching { source.close() }
                throw error
            }
            return Plan(order.copyOf(), sizes, open)
        }
    }
}
