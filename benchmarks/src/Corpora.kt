package io.github.yuroyami.archivekodec.benchmarks

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.packbits.PackBits
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsVariant
import io.github.yuroyami.archivekodec.wrapper.Zlib

/**
 * The corpora suite: real files, many small entries, and the streams two consumers decode.
 * It has no baseline; it reports, and `run.py --suite corpora` checks every case is there.
 *
 * - Every file run.py names in BENCHMARK_CORPUS_FILES (the Canterbury corpus of benchmarks/corpora.json;
 *   the large set too in the full profile), decoded and encoded by every codec at its default level.
 * - A ZIP and a TAR of 10,000 entries of 0 to 200 bytes, written and read whole.
 * - zlib-compressed PNG scanlines, and the FlateDecode, LZWDecode and RunLengthDecode streams of PDF.
 */
internal fun runCorporaBenchmarks(platform: String, profile: String) {
    val warmupNs = if (profile == "smoke") 100_000_000.0 else 250_000_000.0
    val sampleNs = if (profile == "smoke") 50_000_000.0 else 100_000_000.0
    val samples = if (profile == "smoke") 3 else 5
    println("BENCHMARK_META {\"platform\":${quote(platform)},\"runtime\":${quote(runtime())}," +
        "\"profile\":${quote(profile)},\"suite\":\"corpora\",\"corpus_version\":1,\"samples\":$samples," +
        "\"codecs\":${codecIds().joinToString(",", "[", "]") { quote(it.name) }}}")
    // Absolute paths, separated by the newline that no path run.py passes contains.
    val files = checkNotNull(environment("BENCHMARK_CORPUS_FILES")) { "BENCHMARK_CORPUS_FILES is not set" }
        .split('\n').filter { it.isNotEmpty() }
    fun report(corpus: String, input: ByteArray, cases: List<Case>, entries: Int = 0) {
        val digest = Crc32.of(input)
        for (case in cases) {
            val output = case.invoke()
            val timing = time(case, warmupNs, sampleNs, samples, 8)
            val perEntry = if (entries > 0) ",\"us_per_entry\":${timing.best / entries / 1000.0}" else ""
            println("BENCHMARK_RESULT {\"suite\":\"corpora\",\"platform\":${quote(platform)},\"operation\":${quote(case.operation)}," +
                "\"corpus\":${quote(corpus)},\"bytes\":${input.size},\"crc32\":$digest," +
                "\"output_bytes\":${if (output is ByteArray) output.size else "null"}," +
                "\"warmup_calls\":${timing.warmupCalls},\"warmup_cpu_ns\":${timing.warmupNs}," +
                "\"iterations\":${timing.iterations},\"cpu_ns_per_call\":${timing.samples.joinToString(prefix = "[", postfix = "]")}," +
                "\"allocated_bytes_per_call\":${timing.allocated?.toString() ?: "null"}," +
                "\"mb_per_second\":${input.size * 1000.0 / timing.best}$perEntry}")
        }
    }
    for (path in files) {
        val file = path.substringAfterLast('/')
        val input = checkNotNull(readFile(path)) { "Missing corpus file $path" }
        val cases = mutableListOf<Case>()
        for (id in codecIds()) {
            val encoder = Codecs.REGISTRY.encoder(id)!!
            val decoder = Codecs.REGISTRY.decoder(id)!!
            val encoded = encoder.compress(input)
            check(decoder.decompress(encoded, LIMITS).contentEquals(input)) { "$id does not round-trip $file" }
            cases += Case("${id.name}.decode") { decoder.decompress(encoded, LIMITS) }
            cases += Case("${id.name}.encode.default") { encoder.compress(input) }
        }
        report("file/$file", input, cases)
    }
    smallEntries(::report)
    consumerStreams(::report)
}

private const val ENTRIES = 10_000

private fun smallEntries(report: (String, ByteArray, List<Case>, Int) -> Unit) {
    val text = corpus("text", 200)
    val names = List(ENTRIES) { "dir${it / 100}/file$it.txt" }
    val sizes = List(ENTRIES) { (it * 7919) % 201 }
    val zipFiles = names.mapIndexed { index, name -> EntrySpec.file(name, text.copyOf(sizes[index])) }
    val tarFiles = names.mapIndexed { index, name -> EntrySpec.file(name, text.copyOf(sizes[index])) }
    val zip = ZipWriter.write(zipFiles)
    val tar = TarWriter.write(tarFiles)
    fun readAll(archive: ByteArray): Long = ArchiveKodec.open(archive).use { reader ->
        var total = 0L
        for (entry in reader.entries()) total += reader.read(entry).size
        total
    }
    val payload = sizes.sum().toLong()
    check(readAll(zip) == payload && readAll(tar) == payload)
    report("entries/zip", zip, listOf(
        Case("zip.read.all") { readAll(zip) },
        Case("zip.write") { ZipWriter.write(zipFiles) },
    ), ENTRIES)
    report("entries/tar", tar, listOf(
        Case("tar.read.all") { readAll(tar) },
        Case("tar.write") { TarWriter.write(tarFiles) },
    ), ENTRIES)
}

private fun consumerStreams(report: (String, ByteArray, List<Case>, Int) -> Unit) {
    // A 512x512 RGB PNG: each scanline is a filter byte then 1536 bytes of a gradient with noise,
    // as ImageKodec inflates IDAT. Filter types cycle through 0 to 4, so the bytes look like real filtered rows.
    val noise = corpus("random", 512 * 1537)
    val scanlines = ByteArray(512 * 1537) { index ->
        val row = index / 1537
        val column = index % 1537
        if (column == 0) (row % 5).toByte() else ((column / 3 + row) and 0xF8 or (noise[index].toInt() and 7)).toByte()
    }
    val idat = Zlib.compress(scanlines)
    check(Codecs.ZLIB.decompress(idat, LIMITS).contentEquals(scanlines))
    report("consumer/png-idat", scanlines, listOf(Case("zlib.decode") { Codecs.ZLIB.decompress(idat, LIMITS) }), 0)

    // A PDF page content stream: text and path operators, as KitePDF decodes FlateDecode, LZWDecode and RunLengthDecode.
    val words = corpus("text", 64 * 1024).decodeToString().split(' ', '\n').filter { it.isNotEmpty() }
    val content = buildString {
        var y = 760
        for ((index, word) in words.withIndex()) {
            if (index % 12 == 0) { append("BT /F1 10 Tf 72 ").append(y).append(" Td ("); y = if (y < 60) 760 else y - 12 }
            append(word).append(' ')
            if (index % 12 == 11) append(") Tj ET\n0.5 w 72 ").append(y).append(" m 540 ").append(y).append(" l S\n")
        }
    }.encodeToByteArray()
    val flate = Zlib.compress(content)
    val lzw = Lzw.encode(content)
    val runLength = PackBitsOptions { variant = PackBitsVariant.PDF_RUN_LENGTH }
    // RunLengthDecode suits images, not text: use a 1-bit scanned page with long white runs.
    val page = ByteArray(2550 / 8 * 3300) { index -> if ((index / 319) % 40 < 3 && index % 319 in 30..280) 0 else -1 }
    val runs = PackBits.encode(page, runLength)
    check(Codecs.ZLIB.decompress(flate, LIMITS).contentEquals(content))
    check(Lzw.decode(lzw).contentEquals(content))
    check(PackBits.decode(runs, runLength).output.contentEquals(page))
    report("consumer/pdf-content", content, listOf(
        Case("pdf.flate.decode") { Codecs.ZLIB.decompress(flate, LIMITS) },
        Case("pdf.lzw.decode") { Lzw.decode(lzw) },
    ), 0)
    report("consumer/pdf-scan", page, listOf(Case("pdf.runlength.decode") { PackBits.decode(runs, runLength).output }), 0)
}
