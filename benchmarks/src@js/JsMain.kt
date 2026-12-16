package io.github.yuroyami.archivekodec.benchmarks

private external val process: dynamic

internal actual fun cpuNanos(): Double {
    val usage = process.cpuUsage()
    return ((usage.user as Double) + (usage.system as Double)) * 1000.0
}
internal actual fun consume(value: Any) { js("globalThis.archivekodecBenchmarkSink = value") }
internal actual fun environment(name: String): String? = process.env[name] as String?
internal actual fun allocatedBytes(): Long = -1
internal actual fun readFile(path: String): ByteArray? {
    val fs = process.getBuiltinModule("node:fs")
    if (!(fs.existsSync(path) as Boolean)) return null
    val buffer = fs.readFileSync(path)
    val length = buffer.length as Int
    return ByteArray(length) { (buffer[it] as Int).toByte() }
}
internal actual fun referenceCryptoCases(input: ByteArray, key: ByteArray): List<Case> = emptyList()
internal actual fun runtime(): String = "Node ${process.version} / V8 ${process.versions.v8}"
internal actual fun referenceCases(input: ByteArray, deflated: ByteArray, stored: Boolean): List<Case> = emptyList()
