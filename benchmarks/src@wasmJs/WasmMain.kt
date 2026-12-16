package io.github.yuroyami.archivekodec.benchmarks

// Kotlin/Wasm reaches Node only through js() bodies that return primitives or strings.
private fun cpuMicros(): Double = js("{ const u = process.cpuUsage(); return u.user + u.system; }")
private fun environment(name: String): String? = js("process.env[name] ?? null")
private fun nodeVersion(): String = js("'Node ' + process.version + ' / V8 ' + process.versions.v8")
private fun loadFile(path: String): Int =
    js("{ const fs = process.getBuiltinModule('node:fs'); if (!fs.existsSync(path)) return -1; globalThis.archivekodecFile = fs.readFileSync(path); return globalThis.archivekodecFile.length; }")
private fun fileByte(index: Int): Int = js("globalThis.archivekodecFile[index]")

private var sink: Any? = null
internal actual fun cpuNanos(): Double = cpuMicros() * 1000.0
internal actual fun consume(value: Any) { sink = value }
internal actual fun profile(): String = environment("BENCHMARK_PROFILE") ?: "smoke"
internal actual fun suite(): String = environment("BENCHMARK_SUITE") ?: "codecs"
internal actual fun only(): String = environment("BENCHMARK_ONLY") ?: ""
internal actual fun allocatedBytes(): Long = -1
internal actual fun readReference(name: String): ByteArray? {
    val directory = checkNotNull(environment("BENCHMARK_REFERENCE_DIR")) { "BENCHMARK_REFERENCE_DIR is not set" }
    val length = loadFile("$directory/$name")
    if (length < 0) return null
    return ByteArray(length) { fileByte(it).toByte() }
}
internal actual fun referenceCryptoCases(input: ByteArray, key: ByteArray): List<Case> = emptyList()
internal actual fun runtime(): String = "Kotlin/Wasm on ${nodeVersion()}"
internal actual fun referenceCases(input: ByteArray, deflated: ByteArray, stored: Boolean): List<Case> = emptyList()
