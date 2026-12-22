package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * The model memory a stream asks for is allocated up front, as the reference decoders do.
 * It is refused above [ArchiveLimits.maxDecoderMemory], so a tiny hostile header cannot
 * demand gigabytes, and above what one array can hold.
 */
private fun checkModelSize(size: Long, limits: ArchiveLimits) {
    if (size > limits.maxDecoderMemory) {
        throw DecompressionBombException("PPMd: model size $size B exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
    }
    if (size > Int.MAX_VALUE - 64) throw ArchiveUnsupportedException("PPMd: model size $size B is too large")
}

/**
 * Run [block], reporting a model or range-coder failure on malformed input as corrupt data. What
 * the caller's sink or source throws comes wrapped in [Passthrough] and leaves unchanged.
 */
private inline fun <T> guarded(block: () -> T): T = try {
    block()
} catch (e: Passthrough) {
    throw e.original
} catch (e: ArchiveException) {
    throw e
} catch (e: RuntimeException) {
    throw ArchiveFormatException("PPMd: corrupt data (${e::class.simpleName})", cause = e)
}

/** Carries an exception of the caller's sink or source through [guarded] untouched. */
private class Passthrough(val original: Throwable) : RuntimeException(original)

private class PassthroughSink(private val sink: io.github.yuroyami.archivekodec.codec.ByteSink) : io.github.yuroyami.archivekodec.codec.ByteSink {
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        try {
            sink.write(bytes, offset, length)
        } catch (e: Throwable) {
            throw Passthrough(e)
        }
    }
}

private class PassthroughSource(private val source: io.github.yuroyami.archivekodec.codec.ByteSource) : io.github.yuroyami.archivekodec.codec.ByteSource {
    override fun read(into: ByteArray, offset: Int, length: Int): Int = try {
        source.read(into, offset, length)
    } catch (e: Throwable) {
        throw Passthrough(e)
    }
}

/**
 * PPMd var.I revision 1 with ZIP's framing (method 98): a 16-bit little-endian header of
 * order - 1 (4 bits), memory in MiB - 1 (8 bits) and the restore method (4 bits), then the
 * range-coded symbols and an end marker.
 */
@ArchiveKodecSpi public object PpmdZip {
    public fun decompress(data: ByteArray, limits: ArchiveLimits, expectedSize: Long? = null, observe: ((PpmdModelStats) -> Unit)? = null): ByteArray {
        if (data.size < 2) throw ArchiveFormatException("PPMd: missing header")
        val header = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val order = (header and 0xF) + 1
        val memory = (((header ushr 4) and 0xFF) + 1).toLong() shl 20
        val restore = header ushr 12
        if (order < 2) throw ArchiveFormatException("PPMd: model order $order is below 2")
        if (restore > 2) throw ArchiveFormatException("PPMd: invalid restore method $restore")
        checkModelSize(memory, limits)
        if (expectedSize != null) limits.checkOutputSize(expectedSize)
        val input = PpmdInput(data, 2, data.size)
        val out = LzOutput(limits, data.size)
        guarded {
            val rc = RangeDecoder8(input)
            if (!rc.init()) throw ArchiveFormatException("PPMd: invalid range coder start")
            val model = Ppmd8(memory.toInt(), order, restore)
            if (expectedSize != null) {
                for (n in 0 until expectedSize) {
                    val symbol = model.decodeSymbol(rc)
                    if (symbol < 0) {
                        throw ArchiveFormatException(if (symbol == -1) "PPMd: end marker after $n of $expectedSize bytes" else "PPMd: corrupt data")
                    }
                    out.put(symbol)
                }
            } else {
                while (true) {
                    val symbol = model.decodeSymbol(rc)
                    if (symbol == -1) break
                    if (symbol < 0) throw ArchiveFormatException("PPMd: corrupt data")
                    out.put(symbol)
                }
                if (!rc.finishedOk) throw ArchiveFormatException("PPMd: range coder did not finish cleanly")
            }
            observe?.invoke(model)
        }
        return out.take()
    }

    /**
     * Decode the stream read from [source] to [sink] and return the byte count. Memory is the
     * model the header asks for, within [ArchiveLimits.maxDecoderMemory], and a window of output.
     */
    public fun decompress(
        source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits,
        expectedSize: Long? = null,
    ): Long {
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(PassthroughSource(source))
        val first = guarded { input.read() }
        val second = guarded { input.read() }
        if (second < 0) throw ArchiveFormatException("PPMd: missing header")
        val header = first or (second shl 8)
        val order = (header and 0xF) + 1
        val memory = (((header ushr 4) and 0xFF) + 1).toLong() shl 20
        val restore = header ushr 12
        if (order < 2) throw ArchiveFormatException("PPMd: model order $order is below 2")
        if (restore > 2) throw ArchiveFormatException("PPMd: invalid restore method $restore")
        checkModelSize(memory, limits)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = PassthroughSink(sink), window = 0)
        out.compressedProgress = { input.streamPosition }
        guarded {
            val rc = RangeDecoder8(PpmdInput(ByteArray(0), 0, 0, input))
            if (!rc.init()) throw ArchiveFormatException("PPMd: invalid range coder start")
            val model = Ppmd8(memory.toInt(), order, restore)
            if (expectedSize != null) {
                // ZIP's framing: the entry's size ends the stream, as in the array decoder.
                limits.checkOutputSize(expectedSize)
                for (n in 0 until expectedSize) {
                    val symbol = model.decodeSymbol(rc)
                    if (symbol < 0) {
                        throw ArchiveFormatException(if (symbol == -1) "PPMd: end marker after $n of $expectedSize bytes" else "PPMd: corrupt data")
                    }
                    out.put(symbol)
                }
                out.flush()
                return out.produced
            }
            while (true) {
                val symbol = model.decodeSymbol(rc)
                if (symbol == -1) break
                if (symbol < 0) throw ArchiveFormatException("PPMd: corrupt data")
                out.put(symbol)
            }
            if (!rc.finishedOk) throw ArchiveFormatException("PPMd: range coder did not finish cleanly")
        }
        guarded { out.flush() }
        if (!guarded { input.atEnd() }) throw ArchiveFormatException("PPMd: trailing bytes after stream", input.streamPosition)
        return out.produced
    }

    /** Encode [data] at 7-Zip's default, level 5 ([PpmdOptions.DEFAULT]). */
    public fun compress(data: ByteArray): ByteArray = compress(data, PpmdOptions.DEFAULT)

    /** Encode [data] at [options]' order, memory and restore method (see [PpmdOptions]). */
    public fun compress(data: ByteArray, options: PpmdOptions): ByteArray {
        val encoder = encoderFor(options, data.size.toLong(), maxOf(64, data.size / 3))
        encoder.feed(data, 0, data.size)
        encoder.finish()
        return encoder.out.takeByteArray()
    }

    private fun encoderFor(options: PpmdOptions, size: Long, capacity: Int): Encoder {
        val order = options.zipOrder
        require(order <= 16) { "ZIP's PPMd takes orders 2 to 16, not $order" }
        return Encoder(order, options.zipMemoryMiB(size), options.zipRestore, capacity)
    }

    /** The model size [compress] picks: 1 MiB per 64 KiB of input, from 1 to 16 MiB. */
    private fun memoryMiB(size: Int) = (size / (64 * 1024)).coerceIn(1, MAX_MEMORY_MIB)

    private const val MAX_MEMORY_MIB = 16
    private const val ORDER = 6

    /** The header, then symbols as they are fed; output accumulates in [out]. */
    private class Encoder(order: Int, memoryMiB: Int, restore: Int, capacity: Int) {
        val out = ByteArrayBuilder(capacity)
        private val rc = RangeEncoder8(out)
        private val model: Ppmd8

        init {
            val header = (order - 1) or ((memoryMiB - 1) shl 4) or (restore shl 12)
            out.append(header.toByte())
            out.append((header ushr 8).toByte())
            model = Ppmd8(memoryMiB shl 20, order, restore)
        }

        fun feed(data: ByteArray, offset: Int, length: Int) {
            for (i in offset until offset + length) model.encodeSymbol(rc, data[i].toInt() and 0xFF)
        }

        fun finish() {
            model.encodeSymbol(rc, -1)
            rc.flush()
        }
    }

    /**
     * Streaming [compress], with the same output: the first MiB is held, since the model's size
     * depends on the input's below that; past it the model is the 16 MiB [compress] picks too,
     * and output is written as it accumulates. With [PpmdOptions], the first sixteenth of the
     * level's memory is held instead, and the output is `compress(data, options)`'s.
     */
    public class EncoderSession internal constructor(
        private val sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        private val options: PpmdOptions?,
    ) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        /** A session with the defaults of [compress]. */
        public constructor(sink: io.github.yuroyami.archivekodec.codec.ByteSink) : this(sink, PpmdOptions.DEFAULT)

        /** Bytes held before the model's memory is known. */
        private val hold: Int = when {
            options == null -> HOLD
            options.memoryMiB != null -> 0
            else -> 1 shl (options.level - 1 + 16)
        }
        private var held: ByteArray? = ByteArray(hold)
        private var size = 0
        private var encoder: Encoder? = null
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            val buffer = held
            if (buffer != null) {
                val n = minOf(length, hold - size)
                bytes.copyInto(buffer, size, at, at + n)
                size += n
                at += n
                if (size < hold) return
                val e = if (options == null) Encoder(ORDER, MAX_MEMORY_MIB, Ppmd8.RESTORE_RESTART, DRAIN + 64)
                else encoderFor(options, size.toLong(), DRAIN + 64)
                encoder = e.also { it.feed(buffer, 0, size) }
                held = null
            }
            val e = encoder!!
            while (at < end) {
                val n = minOf(end - at, DRAIN)
                e.feed(bytes, at, n)
                at += n
                if (e.out.size >= DRAIN) drain(e)
            }
            if (e.out.size >= DRAIN) drain(e)
        }

        /** Writes the bytes coded so far; PPMd cannot end a piece early. */
        override fun flush() {
            check(!finished) { "the session is finished" }
            encoder?.let { drain(it) }
        }

        override fun finish() {
            if (finished) return
            finished = true
            val buffer = held
            if (buffer != null) {
                val data = buffer.copyOf(size)
                val bytes = if (options == null) compress(data) else compress(data, options)
                sink.write(bytes, 0, bytes.size)
                held = null
                return
            }
            val e = encoder!!
            e.finish()
            drain(e)
        }

        private fun drain(e: Encoder) {
            if (e.out.size == 0) return
            val bytes = e.out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        private companion object {
            const val HOLD = MAX_MEMORY_MIB * 64 * 1024
            const val DRAIN = 64 * 1024
        }
    }
}

/** PPMd var.H as 7z stores it (method 03 04 01): properties are the order and a 32-bit memory size. */
@ArchiveKodecSpi public object Ppmd7z {
    /** The 5 coder properties 7z stores for [compress] of [size] bytes at [options]: the order and the memory, little-endian. */
    public fun properties(options: PpmdOptions, size: Long): ByteArray {
        val memory = options.sevenZipMemory(size)
        return byteArrayOf(options.sevenZipOrder.toByte(), memory.toByte(), (memory ushr 8).toByte(),
            (memory ushr 16).toByte(), (memory ushr 24).toByte())
    }

    /** Encode [data] as 7-Zip's PPMd var.H encoder does at [options], without an end marker; the size goes in the 7z header. */
    public fun compress(data: ByteArray, options: PpmdOptions): ByteArray {
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        val rc = RangeEncoder7(out)
        val model = Ppmd7(options.sevenZipMemory(data.size.toLong()), options.sevenZipOrder)
        for (b in data) model.encodeSymbol(rc, b.toInt() and 0xFF)
        rc.flush()
        return out.takeByteArray()
    }

    /**
     * Streaming [compress] with the same output and [properties] for the whole input: the first
     * sixteenth of the level's memory is held, since the model's size depends on the input's
     * below that (nothing is held when [PpmdOptions.memoryMiB] is set); past it the model has the
     * level's memory and output is written as it accumulates. [properties] are known at [finish].
     */
    public class EncoderSession(
        private val sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        private val options: PpmdOptions,
    ) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val hold: Int = if (options.memoryMiB != null) 0 else (1 shl (19 + options.level)) / 16
        private var held: ByteArrayBuilder? = ByteArrayBuilder(minOf(hold, 64 * 1024))
        private var out: ByteArrayBuilder? = null
        private var rc: RangeEncoder7? = null
        private var model: Ppmd7? = null
        private var total = 0L
        private var result: ByteArray? = null

        /** The coder properties, once [finish] has returned. */
        public val properties: ByteArray get() = checkNotNull(result) { "the session is not finished" }.copyOf()

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(result == null) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            total += length
            val buffer = held
            if (buffer != null) {
                buffer.append(bytes, offset, length)
                if (buffer.size <= hold) return
                held = null
                start()
                val pending = buffer.takeByteArray()
                feed(pending, 0, pending.size)
                return
            }
            feed(bytes, offset, length)
        }

        private fun start() {
            val o = ByteArrayBuilder(DRAIN + 64)
            out = o
            rc = RangeEncoder7(o)
            model = Ppmd7(options.sevenZipMemory(Long.MAX_VALUE), options.sevenZipOrder)
        }

        private fun feed(bytes: ByteArray, offset: Int, length: Int) {
            val m = model!!
            val r = rc!!
            for (i in offset until offset + length) {
                m.encodeSymbol(r, bytes[i].toInt() and 0xFF)
                if ((i and 0xFFF) == 0) drain(false)
            }
            drain(false)
        }

        private fun drain(all: Boolean) {
            val o = out!!
            if (o.size == 0 || (!all && o.size < DRAIN)) return
            val bytes = o.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        /** Writes the bytes coded so far; PPMd cannot end a piece early. */
        override fun flush() {
            check(result == null) { "the session is finished" }
            if (out != null) drain(true)
        }

        override fun finish() {
            if (result != null) return
            val buffer = held
            if (buffer != null) {
                val data = buffer.takeByteArray()
                held = null
                val bytes = compress(data, options)
                sink.write(bytes, 0, bytes.size)
            } else {
                rc!!.flush()
                drain(true)
            }
            result = properties(options, total)
        }

        private companion object {
            const val DRAIN = 64 * 1024
        }
    }

    /** The model that [properties] describe, checked against [limits] before it is allocated. */
    private fun model(properties: ByteArray, limits: ArchiveLimits): Ppmd7 {
        if (properties.size < 5) throw ArchiveFormatException("7z: PPMd properties are too short")
        val order = properties[0].toInt() and 0xFF
        val memory = (properties[1].toLong() and 0xFF) or ((properties[2].toLong() and 0xFF) shl 8) or
            ((properties[3].toLong() and 0xFF) shl 16) or ((properties[4].toLong() and 0xFF) shl 24)
        if (order < 2 || order > Ppmd7.MAX_ORDER) throw ArchiveFormatException("7z: invalid PPMd order $order")
        if (memory < (1 shl 11) || memory > 0xFFFFFFFFL - 12 * 3) throw ArchiveFormatException("7z: invalid PPMd memory size $memory")
        checkModelSize(memory, limits)
        return Ppmd7(memory.toInt(), order)
    }

    private fun decode(input: PpmdInput, out: LzOutput, properties: ByteArray, size: Long, limits: ArchiveLimits): Ppmd7 {
        val rc = RangeDecoder7(input)
        val model = model(properties, limits)
        if (!rc.init()) throw ArchiveFormatException("7z: invalid PPMd range coder start")
        for (n in 0 until size) {
            val symbol = model.decodeSymbol(rc)
            if (symbol < 0) {
                throw ArchiveFormatException(if (symbol == -1) "7z: PPMd end marker after $n of $size bytes" else "7z: corrupt PPMd data")
            }
            out.put(symbol)
        }
        return model
    }

    /** Decode the [size] bytes of [data] under the 7z coder [properties]. */
    public fun decompress(data: ByteArray, properties: ByteArray, size: Long, limits: ArchiveLimits, observe: ((PpmdModelStats) -> Unit)? = null): ByteArray {
        limits.checkOutputSize(size)
        val out = LzOutput(limits, data.size)
        guarded {
            val model = decode(PpmdInput(data, 0, data.size), out, properties, size, limits)
            observe?.invoke(model)
        }
        return out.take()
    }

    /** Decode [size] bytes from [source] to [sink]; memory is the model and an output buffer. */
    public fun decompress(
        source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        properties: ByteArray, size: Long, limits: ArchiveLimits,
    ): Long {
        limits.checkOutputSize(size)
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(PassthroughSource(source))
        val out = LzOutput(limits, Int.MAX_VALUE, sink = PassthroughSink(sink), window = 0)
        out.compressedProgress = { input.streamPosition }
        guarded {
            decode(PpmdInput(ByteArray(0), 0, 0, input), out, properties, size, limits)
            out.flush()
        }
        return out.produced
    }
}
