package io.github.yuroyami.archivekodec.benchmarks

private external val process: dynamic

internal actual fun cpuNanos(): Double {
    val usage = process.cpuUsage()
    return ((usage.user as Double) + (usage.system as Double)) * 1000.0
}
internal actual fun consume(value: Any) { js("globalThis.archivekodecBenchmarkSink = value") }
internal actual fun profile(): String = (process.env.BENCHMARK_PROFILE as String?) ?: "smoke"
internal actual fun allocatedBytes(): Long = -1
internal actual fun only(): String = (process.env.BENCHMARK_ONLY as String?) ?: ""
internal actual fun readReference(name: String): ByteArray? {
    val directory = checkNotNull(process.env.BENCHMARK_REFERENCE_DIR as String?) { "BENCHMARK_REFERENCE_DIR is not set" }
    val fs = process.getBuiltinModule("node:fs")
    val path = "$directory/$name"
    if (!(fs.existsSync(path) as Boolean)) return null
    val buffer = fs.readFileSync(path)
    val length = buffer.length as Int
    return ByteArray(length) { (buffer[it] as Int).toByte() }
}
internal actual fun suite(): String = (process.env.BENCHMARK_SUITE as String?) ?: "codecs"
internal actual fun referenceCryptoCases(input: ByteArray, key: ByteArray): List<Case> = emptyList()
internal actual fun runtime(): String = "Node ${process.version} / V8 ${process.versions.v8}"
internal actual fun referenceCases(input: ByteArray, deflated: ByteArray, stored: Boolean): List<Case> = emptyList()
