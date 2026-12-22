package io.github.yuroyami.archivekodec.benchmarks

import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.checksum.Crc32c
import io.github.yuroyami.archivekodec.checksum.Crc64
import io.github.yuroyami.archivekodec.checksum.XxHash32
import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.ceil
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.KotlinCryptoProvider

internal expect fun cpuNanos(): Double
internal expect fun consume(value: Any)
/** An environment variable, or null. */
internal expect fun environment(name: String): String?
/** A whole file, or null when it does not exist. */
internal expect fun readFile(path: String): ByteArray?
internal fun profile(): String = environment("BENCHMARK_PROFILE") ?: "smoke"
internal expect fun runtime(): String
internal expect fun referenceCases(input: ByteArray, deflated: ByteArray, stored: Boolean): List<Case>
/** The suite that BENCHMARK_SUITE names: `codecs` (the default), `corpora`, `crypto`, `speed` or `streams`. */
internal fun suite(): String = environment("BENCHMARK_SUITE") ?: "codecs"
/** BENCHMARK_ONLY: `operation|corpus|bytes` keys separated by commas, to re-run only those cases; the streams suite takes operations alone. Empty runs all. */
internal fun only(): String = environment("BENCHMARK_ONLY") ?: ""
/** A file from benchmarks/reference, or null when it does not exist. */
internal fun readReference(name: String): ByteArray? =
    readFile(checkNotNull(environment("BENCHMARK_REFERENCE_DIR")) { "BENCHMARK_REFERENCE_DIR is not set" } + "/" + name)
/** Bytes this thread has allocated so far, or -1 where the runtime cannot tell. */
internal expect fun allocatedBytes(): Long
internal expect fun referenceCryptoCases(input: ByteArray, key: ByteArray): List<Case>

internal class Case(val operation: String, val invoke: () -> Any)

// All corpus generation and compression of decoder inputs happen outside timing.
// The benchmarks-jvm and benchmarks-js apps call this from their main functions.
fun runBenchmarks(platform: String) {
    val profile = profile()
    require(profile in listOf("smoke", "full")) { "BENCHMARK_PROFILE must be smoke or full" }
    when (suite()) {
        "codecs" -> runCodecBenchmarks(platform, profile)
        "corpora" -> runCorporaBenchmarks(platform, profile)
        "speed" -> runSpeedBenchmarks(platform, profile)
        "crypto" -> runCryptoBenchmarks(platform, profile)
        "streams" -> runStreamBenchmarks(platform, profile)
        else -> throw IllegalArgumentException("BENCHMARK_SUITE must be codecs, corpora, crypto, speed or streams")
    }
}

/**
 * The encoder settings each codec is measured at. A codec missing here is measured at its default only,
 * so a newly registered codec is benchmarked without an edit.
 */
private val LEVELS: Map<String, List<Pair<String, CodecOptions>>> = run {
    val deflate = listOf(1, 6, 9).map { "$it" to DeflateOptions { level = it } }
    mapOf(
        "deflate" to deflate, "zlib" to deflate, "gzip" to deflate,
        "bzip2" to listOf(1, 9).map { level -> "$level" to Bzip2Options.DEFAULT.copy { this.level = level } },
    )
}

/** One case per checksum, and per codec a decoder case and an encoder case for each level. */
private const val REFERENCE_SIZE = 65536
// The runs corpus compresses past the default 10,000:1 ratio limit; the benchmarks time decoding, not the limit.
internal val LIMITS = ArchiveLimits { maxCompressionRatio = Int.MAX_VALUE }
private val REFERENCE_CORPORA = setOf("text", "runs")

private fun codecCases(input: ByteArray, corpusName: String): List<Case> {
    val cases = mutableListOf(
        Case("crc32") { Crc32.of(input) },
        Case("crc32c") { Crc32c.of(input) },
        Case("adler32") { Adler32.of(input) },
        Case("crc64") { Crc64.of(input) },
        Case("xxhash32") { XxHash32.hash(input) },
    )
    for (id in codecIds()) {
        val encoder = checkNotNull(Codecs.REGISTRY.encoder(id)) { "$id has no encoder" }
        val decoder = checkNotNull(Codecs.REGISTRY.decoder(id)) { "$id has no decoder" }
        val encoded = encoder.compress(input)
        check(decoder.decompress(encoded, LIMITS).contentEquals(input)) { "$id does not round-trip" }
        cases += Case("${id.name}.decode") { decoder.decompress(encoded, LIMITS) }
        // Streams a reference tool wrote (benchmarks/reference/make.py), so decoding is not timed only on our own encoder's choices.
        if (input.size == REFERENCE_SIZE && corpusName in REFERENCE_CORPORA) readReference("$corpusName.${id.name}")?.let { reference ->
            check(decoder.decompress(reference, LIMITS).contentEquals(input)) { "$id does not decode the reference $corpusName stream" }
            cases += Case("${id.name}.decode.reference") { decoder.decompress(reference, LIMITS) }
        }
        val levels = LEVELS[id.name]
        if (levels == null) {
            cases += Case("${id.name}.encode.default") { encoder.compress(input) }
        } else for ((name, options) in levels) {
            check(decoder.decompress(encoder.compress(input, options), LIMITS).contentEquals(input)) { "$id level $name does not round-trip" }
            cases += Case("${id.name}.encode.$name") { encoder.compress(input, options) }
        }
    }
    return cases
}

/** Every codec of the umbrella registry except STORE, which copies bytes. */
internal fun codecIds(): List<CodecId> = Codecs.REGISTRY.implemented.distinct().filter { it != CodecId.STORE }

private fun runCodecBenchmarks(platform: String, profile: String) {
    val sizes = if (profile == "smoke") listOf(100, 1024, 65536) else listOf(100, 1024, 65536, 4194304)
    val warmupNs = if (profile == "smoke") 100_000_000.0 else 250_000_000.0
    val sampleNs = if (profile == "smoke") 50_000_000.0 else 100_000_000.0
    val samples = if (profile == "smoke") 3 else 5
    println("BENCHMARK_META {\"platform\":${quote(platform)},\"runtime\":${quote(runtime())}," +
        "\"profile\":${quote(profile)},\"corpus_version\":1,\"samples\":$samples," +
        "\"codecs\":${codecIds().joinToString(",", "[", "]") { quote(it.name) }}}")
    val selected = only().split(',').filter { it.isNotEmpty() }.toSet()
    calibrate(platform, "first", warmupNs, sampleNs, samples)
    for (size in sizes) for (kind in listOf("text", "random", "runs", "stored")) {
        if (selected.isNotEmpty() && selected.none { it.endsWith("|$kind|$size") }) continue
        // Time alone can expire during class loading or interpretation, leaving
        // tiny cases below JIT invocation thresholds. Exercise them repeatedly.
        val minimumWarmupCalls = (4_194_304 / size).coerceIn(8, 20_000)
        val input = corpus(kind, size)
        val isStored = kind == "stored"
        // The stored corpus measures DEFLATE's stored-block path only.
        val deflated = if (isStored) storedBlocks(input) else Deflate.encode(input)
        check(Inflate.inflate(deflated).contentEquals(input))
        val cases = if (isStored) mutableListOf(Case("deflate.decode") { Inflate.inflate(deflated) }) else codecCases(input, kind).toMutableList()
        cases += referenceCases(input, deflated, isStored)
        val digest = Crc32.of(input)
        for (case in cases) {
            if (selected.isNotEmpty() && "${case.operation}|$kind|$size" !in selected) continue
            val output = case.invoke()
            val outputBytes = if (output is ByteArray) output.size.toString() else "null"
            val timing = time(case, warmupNs, sampleNs, samples, minimumWarmupCalls)
            val mbps = size * 1000.0 / timing.best
            println("BENCHMARK_RESULT {\"platform\":${quote(platform)},\"operation\":${quote(case.operation)}," +
                "\"corpus\":${quote(kind)},\"bytes\":$size,\"crc32\":$digest,\"output_bytes\":$outputBytes," +
                "\"warmup_calls\":${timing.warmupCalls},\"warmup_cpu_ns\":${timing.warmupNs}," +
                "\"iterations\":${timing.iterations},\"cpu_ns_per_call\":${timing.samples.joinToString(prefix = "[", postfix = "]")}," +
                "\"allocated_bytes_per_call\":${timing.allocated?.toString() ?: "null"}," +
                "\"mb_per_second\":$mbps}")
        }
    }
    calibrate(platform, "last", warmupNs, sampleNs, samples)
}

/**
 * A fixed reference workload, timed before and after the suite: a bitwise CRC-32 over 1 MiB, with no table,
 * so it measures the machine's integer speed and not the library. The gate divides every time by it.
 */
internal fun calibrate(platform: String, position: String, warmupNs: Double, sampleNs: Double, samples: Int) {
    val input = corpus("random", 1 shl 20)
    val timing = time(Case("calibration") { bitwiseCrc32(input) }, warmupNs, sampleNs, samples, 8)
    println("BENCHMARK_CALIBRATION {\"platform\":${quote(platform)},\"position\":${quote(position)}," +
        "\"cpu_ns_per_call\":${timing.samples.joinToString(prefix = "[", postfix = "]")}}")
}

private fun bitwiseCrc32(input: ByteArray): Int {
    var crc = -1
    for (byte in input) {
        crc = crc xor (byte.toInt() and 0xFF)
        repeat(8) { crc = (crc ushr 1) xor (0xEDB88320.toInt() and -(crc and 1)) }
    }
    return crc.inv()
}

internal class Timing(val warmupCalls: Int, val warmupNs: Double, val iterations: Int, val samples: List<Double>, val allocated: Long?) {
    val best: Double get() = samples.min()
}

/**
 * Warm up for [warmupNs] and [minimumCalls] calls, but stop once warm-up has taken ten times [warmupNs]:
 * a case that slow per call (bzip2 on 100 bytes sets up 900 kB blocks) has had its loops compiled long before.
 */
private fun warmingUp(warmup: Double, calls: Int, warmupNs: Double, minimumCalls: Int): Boolean =
    warmup < warmupNs || (calls < minimumCalls && warmup < 10 * warmupNs)

// Time alone can expire during class loading or interpretation, so warm-up also needs a minimum number of calls.
internal fun time(case: Case, warmupNs: Double, sampleNs: Double, samples: Int, minimumWarmupCalls: Int): Timing {
    fun measure(iterations: Int): Double {
        val start = cpuNanos()
        repeat(iterations) { consume(case.invoke()) }
        return cpuNanos() - start
    }
    var iterations = 1
    var warmup = 0.0
    var warmupCalls = 0
    var elapsed: Double
    do {
        elapsed = measure(iterations)
        warmup += elapsed
        warmupCalls += iterations
        if (warmingUp(warmup, warmupCalls, warmupNs, minimumWarmupCalls)) {
            iterations = minOf(iterations * 2, 1_048_576)
        }
    } while (warmingUp(warmup, warmupCalls, warmupNs, minimumWarmupCalls))
    iterations = ceil(sampleNs * iterations / elapsed.coerceAtLeast(1.0))
        .coerceIn(1.0, 1_048_576.0).toInt()
    val allocatedBefore = allocatedBytes()
    val times = List(samples) { measure(iterations) / iterations }
    val allocatedAfter = allocatedBytes()
    val allocated = if (allocatedBefore < 0 || allocatedAfter < 0) null else (allocatedAfter - allocatedBefore) / (samples.toLong() * iterations)
    val timing = Timing(warmupCalls, warmup, iterations, times, allocated)
    check(timing.best.isFinite() && timing.best > 0) { "Invalid CPU timer result for ${case.operation}" }
    return timing
}

private const val PASSWORD = "correct horse battery staple"

/**
 * Encryption through the core's built-in provider. AES, HMAC and whole WinZip AES entries report MB/s of
 * input. The key derivations run once for each WinZip AES entry or 7z reader, so they report CPU time per call.
 */
@OptIn(ExperimentalEncodingApi::class)
private fun runCryptoBenchmarks(platform: String, profile: String) {
    val sizes = if (profile == "smoke") listOf(65536) else listOf(65536, 4194304)
    val warmupNs = if (profile == "smoke") 100_000_000.0 else 250_000_000.0
    val sampleNs = if (profile == "smoke") 50_000_000.0 else 100_000_000.0
    val samples = if (profile == "smoke") 3 else 5
    println("BENCHMARK_META {\"platform\":${quote(platform)},\"runtime\":${quote(runtime())}," +
        "\"profile\":${quote(profile)},\"suite\":\"crypto\",\"corpus_version\":1,\"samples\":$samples}")
    val crypto = BuiltInCryptoProvider
    val key128 = ByteArray(16) { it.toByte() }
    val key256 = ByteArray(32) { it.toByte() }
    val iv = ByteArray(16) { (3 * it).toByte() }
    val options = ArchiveOpenOptions { password = ArchivePasswordProvider.of(PASSWORD) }
    for (size in sizes) {
        val input = corpus("random", size)
        val files = listOf(EntrySpec.file("random.bin", input) { method = CodecId.STORE })
        val zip = ZipWriter.write(files, ZipWriteOptions { encryption = ZipEncryption(PASSWORD.toCharArray()) })
        check(ArchiveKodec.open(zip, options).use { it.read(it.entries().single()) }.contentEquals(input))
        val cases = listOf(BuiltInCryptoProvider to "", KotlinCryptoProvider to "kotlin.").flatMap { (crypto, prefix) ->
            listOf(
                Case("${prefix}aes128.ecb") { input.copyOf().also { out -> crypto.aes(key128).use { it.encryptBlocks(out, 0, out.size) } } },
                Case("${prefix}aes256.ecb") { input.copyOf().also { out -> crypto.aes(key256).use { it.encryptBlocks(out, 0, out.size) } } },
                Case("${prefix}aes256.cbc.decrypt") { input.copyOf().also { out -> crypto.aes(key256).use { it.decryptCbc(iv.copyOf(), out, 0, out.size) } } },
                Case("${prefix}hmac.sha1") { crypto.hmac(CryptoHash.SHA1, key256).use { it.update(input); it.finish() } },
                Case("${prefix}hmac.sha256") { crypto.hmac(CryptoHash.SHA256, key256).use { it.update(input); it.finish() } },
            )
        } + listOf(
            Case("winzip.aes256.write") { ZipWriter.write(files, ZipWriteOptions { encryption = ZipEncryption(PASSWORD.toCharArray()) }) },
            Case("winzip.aes256.read") { ArchiveKodec.open(zip, options).use { it.read(it.entries().single()) } },
        ) + referenceCryptoCases(input, key256)
        for (case in cases) {
            val timing = time(case, warmupNs, sampleNs, samples, (4_194_304 / size).coerceIn(8, 20_000))
            cryptoResult(platform, case, size, timing, "\"mb_per_second\":${size * 1000.0 / timing.best}")
        }
    }
    val password = PASSWORD.encodeToByteArray()
    val salt = ByteArray(16) { it.toByte() }
    val sevenZip = Base64.decode(AES_7Z)
    val sevenZipOptions = ArchiveOpenOptions { this.password = ArchivePasswordProvider.of("SECRET") }
    check(ArchiveKodec.open(sevenZip, sevenZipOptions).use { it.read(it.entries().single()) }.size == 3000)
    val perCall = listOf(
        // One WinZip AES-256 entry: 66 bytes of key material from 1000 iterations.
        Case("pbkdf2.sha1.1000") { crypto.pbkdf2(CryptoHash.SHA1, password, salt, 1000, 66) },
        Case("kotlin.pbkdf2.sha1.1000") { KotlinCryptoProvider.pbkdf2(CryptoHash.SHA1, password, salt, 1000, 66) },
        // A RAR 5 key: 2^15 rounds, plus the 32 of its check value.
        Case("pbkdf2.sha256.32800") { crypto.pbkdf2(CryptoHash.SHA256, password, salt, 32_800, 32) },
        Case("kotlin.pbkdf2.sha256.32800") { KotlinCryptoProvider.pbkdf2(CryptoHash.SHA256, password, salt, 32_800, 32) },
        // A fresh reader derives the key with 2^19 SHA-256 rounds, then decrypts and decodes 3000 bytes.
        Case("sevenzip.aes.open") { ArchiveKodec.open(sevenZip, sevenZipOptions).use { it.read(it.entries().single()) } },
    )
    for (case in perCall) {
        val timing = time(case, warmupNs, sampleNs, samples, 8)
        cryptoResult(platform, case, 0, timing, "\"ms_per_call\":${timing.best / 1_000_000.0}")
    }
}

private fun cryptoResult(platform: String, case: Case, size: Int, timing: Timing, measure: String) {
    println("BENCHMARK_RESULT {\"suite\":\"crypto\",\"platform\":${quote(platform)},\"operation\":${quote(case.operation)}," +
        "\"bytes\":$size,\"warmup_calls\":${timing.warmupCalls},\"warmup_cpu_ns\":${timing.warmupNs}," +
        "\"iterations\":${timing.iterations},\"cpu_ns_per_call\":${timing.samples.joinToString(prefix = "[", postfix = "]")},$measure}")
}

internal fun quote(value: String): String = "\"" + value.replace("\\", "\\\\")
    .replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

internal fun corpus(kind: String, size: Int): ByteArray {
    var state = 42
    fun random(): Int {
        state = state xor (state shl 13)
        state = state xor (state ushr 17)
        state = state xor (state shl 5)
        return state and Int.MAX_VALUE
    }
    if (kind == "runs") return ByteArray(size) { 65 }
    if (kind != "text") return ByteArray(size) { random().toByte() }
    val words = ("the archive contains files with names and data every entry has a size " +
        "read write stream buffer checksum block compressed bytes kotlin portable format").split(' ')
    val result = ByteArray(size)
    var at = 0
    while (at < size) {
        val word = words[random() % words.size]
        for (char in word) if (at < size) result[at++] = char.code.toByte()
        if (at < size) result[at++] = if (random() % 12 == 0) 10 else 32
    }
    return result
}

// RFC 1951 stored blocks: byte-aligned header, LEN, one's-complement NLEN, payload.
private fun storedBlocks(input: ByteArray): ByteArray {
    val blocks = (input.size + 65534) / 65535
    val output = ByteArray(input.size + 5 * blocks)
    var source = 0
    var dest = 0
    while (source < input.size) {
        val count = minOf(65535, input.size - source)
        output[dest++] = if (source + count == input.size) 1 else 0
        output[dest++] = count.toByte()
        output[dest++] = (count ushr 8).toByte()
        output[dest++] = count.inv().toByte()
        output[dest++] = (count.inv() ushr 8).toByte()
        input.copyInto(output, dest, source, source + count)
        dest += count
        source += count
    }
    return output
}

// 7-Zip 23.01, `7z a -pSECRET`: one 3000-byte file, LZMA2 inside AES-256 with 2^19 key rounds.
private const val AES_7Z =
    "N3q8ryccAASfFOpdkAQAAAAAAABqAAAAAAAAADRahtSyU6FiiHMcOkIHS8gZh+8nKHnbOSFQ9CeFh/sSkvxYev4DBNv+LxBirUCs" +
    "YXDYNQA1bgZBqiIKw6jwJNv93fUCFhjlOekLJ9dToR8TQnqmjVDM9c90pm7RDQ5z/64hyBt7pGVsXuR52Sy+8IGwbusfBs547A4Y" +
    "lAIvDDEQKeUfP36jtYrC2ODbCz6rP1TzUVfc8Cs4mkD2eQeVQMnAgxXsHlbwuRwrbalnlH+MLTtwGJbnszkHm8uEXGpkfZi3ajka" +
    "ocm+4RC24Lb9LKHVFJJNday4/5LFR4rK/swCJZtTe3ErTS/gqD1s37JbeXI0BO1MvFOKi6olSPJaXhJB3xuJHGJ0hZMZOk9zFzkk" +
    "Ce7+8u2IwQmlXEue6FyDnCrNVuhUDVQwwTAhuEphyu7gRuPFCaLw4cowD8At2/MgByC5yD488hW9dKxn04Ry0+/MkCZZvZCyDiL5" +
    "qeMQHxNBsh4aRmYeAMjDVHy8ZSuabxxrlhSlSGm5/F8tBAgowYBbQLq7IURVP4lczcrdMJiQzAeK9on07snQY1ToWKCJfpJfy73A" +
    "6lMpuYfdr7mQdAtFnTwHNa64eQHN5eZWF3VgLhXwrJLgjIoNlJeEJFH4NBPa9p5kd2wUni4yQiL21OD9B0S7ultVX9U986KXl7Hf" +
    "fXE1cjQfmAeqMG0MohwLUx5Nv5Q3oLSnW1l/o5oGL3Kh6/+gC1kC64Q+7mnjkODzhxpWU4cDJ/Zlr8lJv8uieXMfR7ELL1B0yBED" +
    "BZsfuUFUJIajaxQF9n2mpT/zOeQxvkgrjkWJFfFgBYeh8Av6J4amaU8/Zbt9XEiRnQX0vDVzroW8xzB3syg4xo50qCXY1mFiT/hs" +
    "yhXo7uGS3DkGx29DHT8qDIDj1U9KwWxvIhrEi9n9iwyg8qfmR4a5VixAh/Tk90cKiG761WvuXC4dckTlbs9Ce3ETvJGs3QY10rgF" +
    "2MeGMzIUhinRHkht4qzUNzJVZPZRh5HbmEQLGADlTOJOE6Dz59LkTAc3rqdXEhhX18aVQC+Mliabf4qJDCGgYq/jXGEBQ/3N8zfC" +
    "ad/nxs7+vzr/IRXoo620GLHs/PWv8Gqw7SXxYI4fj8eMXiozsuqXuFR/5KqPziENU0jRqwtdkcTt+CftwXX9GSYdoPJU3uJ4dJh2" +
    "Bg0oRsP3w8PhqvWyCqKG7PlHA0ylfoxrCoJv1JLh+OPDjQ2OclZvVmtyW5E2BUc5c/1DVf81xm+w2KiwqSFXjPx6MK9HTcT/UaDQ" +
    "zP6RrbC7ovIJbwfKynjHISuXpKCbbGX1uGWZYBhx6s3G13KtE6MMTwRgzVW/Qm8r2ROqZ5uRi4Nu+47odVbRIwnTOmr+OYAg1fxA" +
    "2SWSAn/hgs2BGICSWsSjMrVLS/7a95yj+zjIH3Lv8S8or9e7T85OuLcfDmAM0wOOuyW05rrg7BS/Be6r6H47MktNq90SfhjYP0e5" +
    "TWsX5obSOYGGYvS3QzEo3Km8JIweaw3gF6/L2E30rg85mVxoiglnWNh4Fw9hwC/EZBJ792rJYTjyupp3FWs9xzxCzl3KeDZ5EET2" +
    "AQQGAAEJhJAABwsBAAIkBvEHARJTDzjymv7pI32M2E+IXCnz5lUhIQEAAQAMhIeLuAAICgEHNwbmAAAFAREPAGkAbgAuAHQAeAB0" +
    "AAAAGQQAAAAAFAoBAFv4ct2pV90BFQYBACCApIEAAA=="
