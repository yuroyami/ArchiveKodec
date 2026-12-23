package io.github.yuroyami.archivekodec.benchmarks

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.cab.CabWriteOptions
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.lha.LhaWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.wim.WimWriteOptions
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider

private const val PASSWORD = "correct horse battery staple"

/** Counts what a decoder or an encoder writes. */
private class Counter : ByteSink {
    var size = 0L
    override fun write(bytes: ByteArray, offset: Int, length: Int) { size += length }
}

/**
 * The streams suite: codecs from a source to a sink and through encoder sessions, next to the same
 * work on arrays, and reads of whole archives whose codecs have no form of their own.
 */
internal fun runStreamBenchmarks(platform: String, profile: String) {
    val smoke = profile == "smoke"
    // Each call takes megabytes, so the JVM needs this long before it has compiled a decoder.
    val warmupNs = 500_000_000.0
    val sampleNs = if (smoke) 50_000_000.0 else 100_000_000.0
    val samples = if (smoke) 3 else 5
    println("BENCHMARK_META {\"platform\":${quote(platform)},\"runtime\":${quote(runtime())}," +
        "\"profile\":${quote(profile)},\"suite\":\"streams\",\"corpus_version\":1,\"samples\":$samples}")
    calibrate(platform, "first", warmupNs, sampleNs, samples)

    // [invoke] returns the size of its output, which the report keeps: a session must not grow it.
    val only = only().split(',').filter { it.isNotEmpty() }.toSet()
    fun report(operation: String, size: Int, invoke: () -> Long) {
        if (only.isNotEmpty() && operation !in only) return
        val output = invoke()
        val timing = time(Case(operation) { invoke() }, warmupNs, sampleNs, samples, 3)
        println("BENCHMARK_RESULT {\"suite\":\"streams\",\"platform\":${quote(platform)},\"operation\":${quote(operation)}," +
            "\"bytes\":$size,\"output_bytes\":$output,\"cpu_ns_per_call\":${timing.samples.joinToString(prefix = "[", postfix = "]")}," +
            "\"mb_per_second\":${size * 1000.0 / timing.best}}")
    }

    val size = if (smoke) 1 shl 20 else 8 shl 20
    val input = corpus("text", size)
    for (id in codecIds()) {
        val encoder = checkNotNull(Codecs.REGISTRY.encoder(id)) { "$id has no encoder" }
        val decoder = checkNotNull(Codecs.REGISTRY.decoder(id)) { "$id has no decoder" }
        // Without options, a session of these codecs uses a lower level than the array call, to save memory.
        // Both rows get the session's level, so their sizes and times compare.
        val options: CodecOptions? = when (id) {
            CodecId.BROTLI -> LevelOptions(1)
            CodecId.LZMA, CodecId.LZMA2, CodecId.XZ, CodecId.LZIP -> LevelOptions(3)
            else -> null
        }
        fun compress(): ByteArray = if (options == null) encoder.compress(input) else encoder.compress(input, options)
        val encoded by lazy { compress() }
        report("${id.name}.decode.array", size) { decoder.decompress(encoded, LIMITS).size.toLong() }
        report("${id.name}.decode.stream", size) { decoder.decompress(ByteSource.of(encoded), Counter(), LIMITS) }
        report("${id.name}.encode.array", size) { compress().size.toLong() }
        report("${id.name}.encode.session", size) {
            val out = Counter()
            val session = if (options == null) encoder.encoder(out) else encoder.encoder(out, options)
            for (at in 0 until size step 65536) session.write(input, at, minOf(65536, size - at))
            session.finish()
            out.size
        }
    }
    // A window far larger than the data that is decoded at a time.
    val wide = Codecs.ZSTD.compress(input, ZstdOptions { level = 3; longDistance = true })
    report("zstd.window27.decode.stream", size) { Codecs.ZSTD.decompress(ByteSource.of(wide), Counter(), LIMITS) }

    fun read(name: String, archive: ByteArray, bytes: Int, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT) = report(name, bytes) {
        ArchiveKodec.open(archive, options).use { reader ->
            val out = Counter()
            reader.readEach(reader.entries().filter { !it.isDirectory }) { out }
            check(out.size == bytes.toLong()) { "$name gave ${out.size} bytes, not $bytes" }
            out.size
        }
    }
    val file = listOf(EntrySpec.file("text.txt", input))
    val locked = ArchiveOpenOptions { password = ArchivePasswordProvider.of(PASSWORD) }
    read("7z.ppmd.read", SevenZipWriter.write(file, SevenZipWriteOptions { methods = listOf(SevenZipCoder.ppmd()); codecs = Codecs.REGISTRY }), size)
    read("7z.aes.read", SevenZipWriter.write(file, SevenZipWriteOptions { password = PASSWORD.toCharArray(); keyDerivationPower = 0 }), size, locked)
    read("zip.aes.read", ZipWriter.write(file, ZipWriteOptions { encryption = ZipEncryption(PASSWORD.toCharArray()) }), size, locked)
    read("cab.lzx.read", CabWriter.write(file, CabWriteOptions { method = CodecId.LZX }), size)
    read("wim.lzx.read", WimWriter.write(file, WimWriteOptions { compression = CodecId.LZX }), size)
    // The library writes no LZMS: wimlib made this file from the first MiB of the same text.
    read("wim.lzms.read", checkNotNull(readReference("text.lzms.wim")) { "Missing text.lzms.wim" }, 1 shl 20)
    read("lha.lh5.read", LhaWriter.write(file), size)
    environment("BENCHMARK_RAR_FILE")?.let { path ->
        val rar = checkNotNull(readFile(path)) { "Missing $path" }
        val total = ArchiveKodec.open(rar).use { reader -> reader.entries().filter { !it.isDirectory }.sumOf { it.size } }
        read("rar.read", rar, total.toInt())
    }

    // Archives of many small files: what each entry costs beside its data.
    val count = if (smoke) 10_000 else 100_000
    val small = List(count) { EntrySpec.file("dir${it / 100}/$it.txt", input.copyOfRange(it * 7, it * 7 + 100)) }
    read("zip.small.read", ZipWriter.write(small), count * 100)
    read("tar.small.read", TarWriter.write(small), count * 100)
    report("zip.small.write", count * 100) { ZipWriter.write(small).size.toLong() }
    report("tar.small.write", count * 100) { TarWriter.write(small).size.toLong() }
    calibrate(platform, "last", warmupNs, sampleNs, samples)
}
