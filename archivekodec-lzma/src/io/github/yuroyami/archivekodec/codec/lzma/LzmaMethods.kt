package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** The archive wire methods that LZMA, LZMA2 and the 7z filters decode. */
@InternalArchiveKodecApi public object LzmaMethods {
    /** ZIP method 14: ZIP's own LZMA header, then one LZMA stream of the entry's size. */
    public val ZIP_LZMA: MethodDecoder = StreamingMethod(
        CodecId.LZMA,
        { input, bytes -> ZipLzma.decompress(bytes, input.limits, input.expectedSize) },
        { input, sink -> ZipLzma.decompress(input.source, sink, input.limits, input.expectedSize) },
    )

    /**
     * ZIP method 14 for writing: ZIP's LZMA header (version 9.20, properties size 5, the
     * properties), then one LZMA stream that ends with an end marker, so a writer sets general
     * purpose bit 1. Takes [LzmaOptions] (level and extreme) or [io.github.yuroyami.archivekodec.codec.LevelOptions].
     */
    public val ZIP_LZMA_ENCODER: MethodEncoder = ZipLzmaEncoder

    /** 7z's LZMA coder (`030101`): five property bytes, then a raw LZMA stream. */
    public val SEVEN_ZIP_LZMA: MethodDecoder = StreamingMethod(CodecId.LZMA, { input, bytes -> sevenZipLzma(input, bytes) }) { input, sink ->
        ZipLzma.decompressRaw(input.source, sink, input.capped(), input.properties, input.expectedSize)
    }

    private fun sevenZipLzma(input: MethodInput, bytes: ByteArray): ByteArray = run {
        val properties = input.properties
        if (properties.size < 5) throw ArchiveFormatException("7z: LZMA properties are too short")
        val lc = LzmaProperties.of(properties[0].toInt() and 0xFF, 0)
        val dictionary = maxOf(4096L, readI32Le(properties, 1).toLong() and 0xFFFFFFFFL)
        val output = LzOutput(input.capped(), bytes.size)
        decodeLzma(RangeDecoder(bytes, 0, bytes.size), LzmaModel.checked(lc, input.limits), output, input.expectedSize, dictionary, markerAllowed = true)
        output.take()
    }

    /** 7z's LZMA2 coder (`21`): one dictionary-size byte, then LZMA2 chunks. */
    public val SEVEN_ZIP_LZMA2: MethodDecoder = StreamingMethod(CodecId.LZMA2, { input, bytes -> sevenZipLzma2(input, bytes) }) { input, sink ->
        if (input.properties.isEmpty() || input.properties[0] > 40) throw ArchiveFormatException("7z: invalid LZMA2 properties")
        Lzma2.decompress(input.source, sink, input.capped(), lzma2DictionarySize(input.properties[0].toInt()), input.expectedSize)
    }

    private fun sevenZipLzma2(input: MethodInput, bytes: ByteArray): ByteArray = run {
        if (input.properties.isEmpty() || input.properties[0] > 40) throw ArchiveFormatException("7z: invalid LZMA2 properties")
        val output = LzOutput(input.capped(), bytes.size)
        Lzma2.decode(bytes, 0, bytes.size, output, lzma2DictionarySize(input.properties[0].toInt()))
        output.take()
    }

    /** 7z's delta filter (`03`): one byte of distance minus one. */
    public val SEVEN_ZIP_DELTA: MethodDecoder = ArrayMethod(CodecId.STORE) { input, bytes ->
        val distance = (input.properties.firstOrNull()?.toInt()?.and(0xFF) ?: 0) + 1
        val out = bytes.copyOf()
        for (i in distance until out.size) out[i] = (out[i] + out[i - distance]).toByte()
        out
    }

    /** 7z's branch filters, by coder id, in the old 03 03 xx xx form and the new one-byte form. */
    public val SEVEN_ZIP_BRANCH: Map<String, MethodDecoder> = mapOf(
        "03030103" to branch(Bcj::x86Decode),
        "03030205" to branch(Bcj::powerPcDecode), "05" to branch(Bcj::powerPcDecode),
        "03030401" to branch(Bcj::ia64Decode), "06" to branch(Bcj::ia64Decode),
        "03030501" to branch(Bcj::armDecode), "07" to branch(Bcj::armDecode),
        "03030701" to branch(Bcj::armThumbDecode), "08" to branch(Bcj::armThumbDecode),
        "03030805" to branch(Bcj::sparcDecode), "09" to branch(Bcj::sparcDecode),
        "0a" to branch(Bcj::arm64Decode),
        "0b" to branch(Bcj::riscVDecode),
    )

    private fun branch(filter: (ByteArray, Int) -> Unit): MethodDecoder = ArrayMethod(CodecId.STORE) { input, bytes ->
        bytes.copyOf().also { filter(it, branchStart(input.properties)) }
    }

    /** A branch filter's optional start offset: four little-endian bytes of properties. */
    private fun branchStart(properties: ByteArray): Int = when (properties.size) {
        0 -> 0
        4 -> readI32Le(properties, 0).also {
            if (it < 0) throw ArchiveUnsupportedException("7z: a branch filter start offset above 2 GiB is not supported")
        }
        else -> throw ArchiveFormatException("7z: branch filter properties must be empty or four bytes")
    }

    /**
     * 7z's LZMA coder (`030101`) for writing: a raw LZMA stream and the five property bytes
     * (lc=3, lp=0, pb=2 and the dictionary size). Takes [LzmaOptions] (level and extreme) or
     * [io.github.yuroyami.archivekodec.codec.LevelOptions]; preset 6 without options. A
     * session holds input up to the preset's dictionary: a stream that ends within it is encoded
     * whole, with the dictionary cut to its size and no end marker, as [MethodEncoder.encode]
     * does; a longer one is encoded as it comes with the preset's dictionary and ends with an end
     * marker, which 7-Zip accepts.
     */
    public val SEVEN_ZIP_LZMA_ENCODER: MethodEncoder = SevenZipLzmaEncoder

    /**
     * 7z's LZMA2 coder (`21`) for writing: LZMA2 chunks and the dictionary-size property byte.
     * Options as [SEVEN_ZIP_LZMA_ENCODER]. Input is encoded in blocks of the preset's dictionary
     * size, each starting with a dictionary reset, so a session's memory stays near one block and
     * its encoder whatever the input's size; input within one block is one block.
     */
    public val SEVEN_ZIP_LZMA2_ENCODER: MethodEncoder = SevenZipLzma2Encoder

    /** 7z's delta filter (`03`) for writing: takes an [XzFilter.Delta] for the distance (1 without options). */
    public val SEVEN_ZIP_DELTA_ENCODER: MethodEncoder = FilterEncoder("03", null)

    /**
     * 7z's branch filters for writing, by coder id as [SEVEN_ZIP_BRANCH] has them. Each takes an
     * [XzFilter.Branch] of its architecture for a start offset (0 without options, when the coder
     * has no properties).
     */
    public val SEVEN_ZIP_BRANCH_ENCODERS: Map<String, MethodEncoder> = mapOf(
        "03030103" to BranchArchitecture.X86, "03030205" to BranchArchitecture.POWER_PC, "05" to BranchArchitecture.POWER_PC,
        "03030401" to BranchArchitecture.IA64, "06" to BranchArchitecture.IA64, "03030501" to BranchArchitecture.ARM,
        "07" to BranchArchitecture.ARM, "03030701" to BranchArchitecture.ARM_THUMB, "08" to BranchArchitecture.ARM_THUMB,
        "03030805" to BranchArchitecture.SPARC, "09" to BranchArchitecture.SPARC, "0a" to BranchArchitecture.ARM64,
        "0b" to BranchArchitecture.RISC_V,
    ).mapValues { (id, architecture) -> FilterEncoder(id, architecture) }

    /** SquashFS compressor 2: one `.lzma` stream per block. */
    public val SQUASHFS_LZMA: MethodDecoder = ArrayMethod(CodecId.LZMA) { input, bytes -> LzmaAlone.decompress(bytes, input.limits) }

    /** SquashFS compressor 4: one `.xz` stream per block. */
    public val SQUASHFS_XZ: MethodDecoder = ArrayMethod(CodecId.XZ) { input, bytes -> Xz.decompress(bytes, input.limits) }

    /**
     * SquashFS compressor 2 for writing: one `.lzma` stream per block whose header gives the
     * block's size, as squashfs-tools writes it. Takes [LzmaOptions] (level and extreme, no
     * filters) or [io.github.yuroyami.archivekodec.codec.LevelOptions]. SquashFS stores no LZMA
     * options, so its properties are empty.
     */
    public val SQUASHFS_LZMA_ENCODER: MethodEncoder = SquashfsLzmaEncoder

    /**
     * SquashFS compressor 4 for writing: one `.xz` stream per block with a CRC-32 check, which
     * the Linux kernel's decoder needs. Takes [LzmaOptions] or
     * [io.github.yuroyami.archivekodec.codec.LevelOptions]; [LzmaOptions.filters] are the branch
     * filters to try on each block (x86, PowerPC, IA-64, ARM, ARM-Thumb and SPARC, without a
     * start offset), keeping the smallest of no filter and each, as `mksquashfs -Xbcj` does.
     * Its properties are the compressor options of an image whose blocks are the encoded data's
     * size (the dictionary size, at least 8 KiB for the metadata blocks, and the filters' bits),
     * empty when the dictionary is that size and no filter is given, as `mksquashfs` leaves them out.
     */
    public val SQUASHFS_XZ_ENCODER: MethodEncoder = SquashfsXzEncoder
}

/** SquashFS's LZMA compressor (2): `.lzma` streams with the size in the header. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SquashfsLzmaEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.LZMA

    private fun preset(options: CodecOptions?): LzmaPreset = if (options == null) LzmaPreset.DEFAULT else LzmaEncoding.lzmaPreset(options)

    override fun check(options: CodecOptions?) {
        preset(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val out = encodeToArray(data, options)
        sink.write(out, 0, out.size)
        return ByteArray(0)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = LzmaAlone.compress(data, preset(options))

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val preset = preset(options)
        val buffer = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1 shl 16)
        // The header holds the size, so the block is encoded whole at finish.
        return object : MethodEncoderSession {
            private var finished = false
            override val properties: ByteArray get() = ByteArray(0)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(!finished) { "the session is finished" }
                buffer.append(bytes, offset, length)
            }
            override fun flush() {}
            override fun fullFlush() {}
            override fun finish() {
                if (finished) return
                finished = true
                val out = LzmaAlone.compress(buffer.takeByteArray(), preset)
                sink.write(out, 0, out.size)
            }
        }
    }
}

/** SquashFS's xz compressor (4): CRC-32 `.xz` streams, the best of the branch filters given, and their options. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SquashfsXzEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.XZ

    private class Settings(val preset: LzmaPreset, val filters: List<XzFilter>)

    private fun settings(options: CodecOptions?): Settings {
        if (options == null) return Settings(LzmaPreset.DEFAULT, emptyList())
        val preset = XzEncoding.lzmaPreset(options, xz = true)
        val filters = (options as? LzmaOptions)?.filters.orEmpty()
        require((options as? LzmaOptions)?.blockSize ?: 0 == 0) { "SquashFS xz blocks are SquashFS's; LzmaOptions.blockSize must be 0" }
        for (filter in filters) {
            require(filter is XzFilter.Branch && filter.startOffset == 0 && filterBit(filter.architecture) != 0) {
                "SquashFS xz takes the x86, PowerPC, IA-64, ARM, ARM-Thumb and SPARC branch filters without a start offset, not $filter"
            }
        }
        require(filters.distinct().size == filters.size) { "SquashFS xz filters are given twice" }
        return Settings(preset, filters)
    }

    private fun filterBit(architecture: BranchArchitecture): Int = when (architecture) {
        BranchArchitecture.X86 -> 1
        BranchArchitecture.POWER_PC -> 2
        BranchArchitecture.IA64 -> 4
        BranchArchitecture.ARM -> 8
        BranchArchitecture.ARM_THUMB -> 16
        BranchArchitecture.SPARC -> 32
        else -> 0
    }

    override fun check(options: CodecOptions?) {
        settings(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val settings = settings(options)
        val out = compress(data, settings)
        sink.write(out, 0, out.size)
        return properties(data.size, settings)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = compress(data, settings(options))

    /** The smallest of no filter and each filter alone, the first of equals. */
    private fun compress(data: ByteArray, settings: Settings): ByteArray {
        var best = Xz.compress(data, settings.preset, crc32 = true)
        for (filter in settings.filters) {
            val candidate = Xz.compress(data, settings.preset, listOf(filter), crc32 = true)
            if (candidate.size < best.size) best = candidate
        }
        return best
    }

    /**
     * u32 dictionary size, u32 filter bits; empty for a dictionary of [size] bytes and no
     * filters. The dictionary is at least 8 KiB, which metadata blocks need.
     */
    private fun properties(size: Int, settings: Settings): ByteArray {
        val used = writerDictionarySize(size, settings.preset)
        var bits = 0
        for (filter in settings.filters) bits = bits or filterBit((filter as XzFilter.Branch).architecture)
        if (bits == 0 && used == size) return ByteArray(0)
        val dictionary = maxOf(used, 8192)
        return ByteArray(8) { (if (it < 4) dictionary ushr (8 * it) else bits ushr (8 * (it - 4))).toByte() }
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val settings = settings(options)
        val buffer = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1 shl 16)
        var size = 0
        // A block is one stream, compressed whole at finish so the filters can be compared.
        return object : MethodEncoderSession {
            private var finished = false
            override val properties: ByteArray get() = properties(size, settings)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(!finished) { "the session is finished" }
                buffer.append(bytes, offset, length)
                size += length
            }
            override fun flush() {}
            override fun fullFlush() {}
            override fun finish() {
                if (finished) return
                finished = true
                val out = compress(buffer.takeByteArray(), settings)
                sink.write(out, 0, out.size)
            }
        }
    }
}

/**
 * A method decoder with an array route for whole reads and a streaming one for reads to a sink,
 * whose memory is the method's window rather than its output.
 */
@OptIn(ExperimentalArchiveImplementation::class)
private class StreamingMethod(
    override val id: CodecId,
    private val array: (MethodInput, ByteArray) -> ByteArray,
    private val stream: (MethodInput, ByteSink) -> Long,
) : MethodDecoder {
    private val whole = ArrayMethod(id, array)
    override fun decode(input: MethodInput, sink: ByteSink): Long = stream(input, sink)
    override fun decodeToArray(input: MethodInput): ByteArray = whole.decodeToArray(input)
}

/** ZIP method 14's encoder: [ZipLzma.compress] whole, [LzmaAlone.EncoderSession] with ZIP's header streaming. */
@OptIn(ExperimentalArchiveImplementation::class)
private object ZipLzmaEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.LZMA

    private fun preset(options: CodecOptions?, streaming: Boolean): LzmaPreset =
        if (options == null) (if (streaming) LzmaPreset.STREAMING else LzmaPreset.DEFAULT) else LzmaEncoding.lzmaPreset(options)

    override fun check(options: CodecOptions?) {
        preset(options, false)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val out = encodeToArray(data, options)
        sink.write(out, 0, out.size)
        return ByteArray(0)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = ZipLzma.compress(data, preset(options, false))

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val session = LzmaAlone.EncoderSession(sink, preset(options, true), zip = true)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = ByteArray(0)
        }
    }
}

private fun sevenZipPreset(options: CodecOptions?): LzmaPreset =
    if (options == null) LzmaPreset.DEFAULT else LzmaEncoding.lzmaPreset(options)

/** The properties of 7z's LZMA coder: the lc/lp/pb byte and the little-endian dictionary size. */
private fun sevenZipLzmaProperties(dictionary: Int): ByteArray = ByteArray(5).also {
    it[0] = DEFAULT_PROPERTIES.byte.toByte()
    for (i in 0 until 4) it[1 + i] = (dictionary ushr (8 * i)).toByte()
}

/** 7z's LZMA coder: whole streams without an end marker, long sessions with one. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SevenZipLzmaEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.LZMA

    override fun check(options: CodecOptions?) {
        sevenZipPreset(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val preset = sevenZipPreset(options)
        val dictionary = writerDictionarySize(data.size, preset)
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        val rc = RangeEncoder(out)
        LzmaEncoder(data, DEFAULT_PROPERTIES, dictionary, preset = preset).encode(rc, 0, data.size)
        rc.flush()
        val bytes = out.takeByteArray()
        sink.write(bytes, 0, bytes.size)
        return sevenZipLzmaProperties(dictionary)
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val preset = sevenZipPreset(options)
        return object : MethodEncoderSession {
            private var held: ByteArrayBuilder? = ByteArrayBuilder(64 * 1024)
            private var stream: LzmaAlone.EncoderSession? = null
            private var result: ByteArray? = null

            override val properties: ByteArray get() = checkNotNull(result) { "the session is not finished" }.copyOf()

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(result == null) { "the session is finished" }
                stream?.let { it.write(bytes, offset, length); return }
                val buffer = held!!
                buffer.append(bytes, offset, length)
                if (buffer.size > preset.dictionarySize) {
                    val started = LzmaAlone.EncoderSession(sink, preset, raw = true)
                    val pending = buffer.takeByteArray()
                    held = null
                    stream = started
                    started.write(pending, 0, pending.size)
                }
            }

            override fun flush() {
                check(result == null) { "the session is finished" }
                stream?.flush()
            }

            override fun finish() {
                if (result != null) return
                val started = stream
                result = if (started != null) {
                    started.finish()
                    sevenZipLzmaProperties(preset.dictionarySize)
                } else {
                    val data = held!!.takeByteArray()
                    held = null
                    encode(data, options, sink)
                }
            }
        }
    }
}

/** 7z's LZMA2 coder: blocks of the preset's dictionary size, each with a dictionary reset. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SevenZipLzma2Encoder : MethodEncoder {
    override val id: CodecId get() = CodecId.LZMA2

    override fun check(options: CodecOptions?) {
        sevenZipPreset(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val session = encoder(sink, options)
        session.write(data, 0, data.size)
        session.finish()
        return session.properties
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val preset = sevenZipPreset(options)
        val blockSize = preset.dictionarySize
        return object : MethodEncoderSession {
            private var block = ByteArray(minOf(blockSize, 64 * 1024))
            private var filled = 0
            private var largest = 0
            private var result: ByteArray? = null

            override val properties: ByteArray get() = checkNotNull(result) { "the session is not finished" }.copyOf()

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(result == null) { "the session is finished" }
                require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
                var at = offset
                val end = offset + length
                while (at < end) {
                    if (filled == block.size && block.size < blockSize) block = block.copyOf(minOf(blockSize, block.size * 2))
                    val n = minOf(end - at, block.size - filled)
                    bytes.copyInto(block, filled, at, at + n)
                    filled += n
                    at += n
                    if (filled == blockSize) emit()
                }
            }

            private fun emit() {
                val dictionary = writerDictionarySize(filled, preset)
                largest = maxOf(largest, dictionary)
                val out = ByteArrayBuilder(maxOf(64, filled / 3))
                Lzma2.encode(if (filled == block.size) block else block.copyOf(filled), dictionary, out, terminate = false, preset = preset)
                val bytes = out.takeByteArray()
                sink.write(bytes, 0, bytes.size)
                filled = 0
            }

            /** LZMA2 can end a block early, but that would change the output: a 7z coder never needs it. */
            override fun flush() {
                check(result == null) { "the session is finished" }
            }

            override fun finish() {
                if (result != null) return
                if (filled > 0) emit()
                sink.write(byteArrayOf(0), 0, 1)
                result = byteArrayOf(lzma2DictionaryBits(maxOf(largest, 4096)).toByte())
            }
        }
    }
}

/**
 * A 7z filter coder for writing, through [FilterSink.encoderOf]: delta when [architecture] is
 * null, else the branch filter of that architecture.
 */
@OptIn(ExperimentalArchiveImplementation::class)
private class FilterEncoder(private val method: String, private val architecture: BranchArchitecture?) : MethodEncoder {
    override val id: CodecId get() = CodecId.STORE

    override fun check(options: CodecOptions?) {
        properties(options)
    }

    /** The coder properties [options] give: delta's distance byte, a branch filter's start offset or none. */
    private fun properties(options: CodecOptions?): ByteArray {
        if (architecture == null) {
            val distance = when (options) {
                null -> 1
                is XzFilter.Delta -> options.distance
                else -> throw IllegalArgumentException("7z delta takes XzFilter.Delta, not ${options::class.simpleName}")
            }
            return byteArrayOf((distance - 1).toByte())
        }
        val start = when (options) {
            null -> 0
            is XzFilter.Branch -> {
                require(options.architecture == architecture) { "7z ${architecture.name} filter takes XzFilter.Branch of ${architecture.name}, not ${options.architecture}" }
                options.startOffset
            }
            else -> throw IllegalArgumentException("7z branch filter takes XzFilter.Branch, not ${options::class.simpleName}")
        }
        return if (start == 0) ByteArray(0) else ByteArray(4) { (start ushr (8 * it)).toByte() }
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val session = encoder(sink, options)
        session.write(data, 0, data.size)
        session.finish()
        return session.properties
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val properties = properties(options)
        val filter = FilterSink.encoderOf(method, properties, sink)!!
        return object : MethodEncoderSession {
            private var finished = false
            override val properties: ByteArray get() = properties.copyOf()
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(!finished) { "the session is finished" }
                filter.write(bytes, offset, length)
            }
            override fun flush() {}
            override fun finish() {
                if (finished) return
                finished = true
                filter.finish()
            }
        }
    }

    override fun toString(): String = "FilterEncoder($method)"
}
