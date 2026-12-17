package io.github.yuroyami.archivekodec.benchmarks

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.LevelOptions

/**
 * The speed suite: the Kotlin half of docs/speed.md (benchmarks/native.py runs it). Each line of
 * BENCHMARK_SPEED_CASES is `codec level corpus input stream`, tab-separated: the input file, and the
 * stream the native library encoded from it at that level. The suite times our encoder at the same
 * level and our decoder on the native stream, so both sides decode the same bytes. Level 0 is the
 * codec's default; a codec without that level reports no encode row.
 */
internal fun runSpeedBenchmarks(platform: String, profile: String) {
    val warmupNs = if (profile == "smoke") 100_000_000.0 else 250_000_000.0
    val sampleNs = if (profile == "smoke") 50_000_000.0 else 100_000_000.0
    val samples = if (profile == "smoke") 3 else 5
    println("BENCHMARK_META {\"platform\":${quote(platform)},\"runtime\":${quote(runtime())}," +
        "\"profile\":${quote(profile)},\"suite\":\"speed\",\"corpus_version\":1,\"samples\":$samples," +
        "\"codecs\":${codecIds().joinToString(",", "[", "]") { quote(it.name) }}}")
    val lines = checkNotNull(environment("BENCHMARK_SPEED_CASES")) { "BENCHMARK_SPEED_CASES is not set" }
        .split('\n').filter { it.isNotBlank() }
    val inputs = HashMap<String, ByteArray>()
    for (line in lines) {
        val (codecName, levelText, corpus, inputPath, streamPath) = line.split('\t')
        val level = levelText.toInt()
        val input = inputs.getOrPut(inputPath) { checkNotNull(readFile(inputPath)) { "Missing input $inputPath" } }
        val cases = mutableListOf<Case>()
        when (codecName) {
            "crc32" -> cases += Case("crc32") { Crc32.of(input) }
            "adler32" -> cases += Case("adler32") { Adler32.of(input) }
            else -> {
                val codec = checkNotNull(Codecs.byName(codecName)) { "No codec named $codecName" }
                val stream = checkNotNull(readFile(streamPath)) { "Missing stream $streamPath" }
                check(codec.decompress(stream, LIMITS).contentEquals(input)) { "$codecName does not decode the native stream of $corpus" }
                cases += Case("$codecName.decode.$level") { codec.decompress(stream, LIMITS) }
                val levels = codec.levels
                if (level == 0) {
                    cases += Case("$codecName.encode.$level") { codec.compress(input) }
                } else if (levels != null && level in levels) {
                    check(codec.decompress(codec.compress(input, LevelOptions(level)), LIMITS).contentEquals(input)) { "$codecName level $level does not round-trip" }
                    cases += Case("$codecName.encode.$level") { codec.compress(input, LevelOptions(level)) }
                }
            }
        }
        for (case in cases) {
            val output = case.invoke()
            val timing = time(case, warmupNs, sampleNs, samples, 3)
            println("BENCHMARK_RESULT {\"suite\":\"speed\",\"platform\":${quote(platform)},\"operation\":${quote(case.operation)}," +
                "\"corpus\":${quote(corpus)},\"bytes\":${input.size}," +
                "\"output_bytes\":${if (output is ByteArray) output.size else "null"}," +
                "\"cpu_ns_per_call\":${timing.best},\"mb_per_second\":${input.size * 1000.0 / timing.best}}")
        }
    }
}
