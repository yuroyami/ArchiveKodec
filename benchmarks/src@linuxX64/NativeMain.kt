package io.github.yuroyami.archivekodec.benchmarks

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.addressOf
import platform.posix.CLOCK_THREAD_CPUTIME_ID
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.clock_gettime
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.getenv
import platform.posix.timespec

private var sink: Any? = null

@OptIn(ExperimentalForeignApi::class)
internal actual fun cpuNanos(): Double = memScoped {
    val time = alloc<timespec>()
    check(clock_gettime(CLOCK_THREAD_CPUTIME_ID, time.ptr) == 0) { "No thread CPU clock" }
    time.tv_sec * 1_000_000_000.0 + time.tv_nsec
}
internal actual fun consume(value: Any) { sink = value }
@OptIn(ExperimentalForeignApi::class)
private fun environment(name: String): String? = getenv(name)?.toKString()
internal actual fun profile(): String = environment("BENCHMARK_PROFILE") ?: "smoke"
internal actual fun suite(): String = environment("BENCHMARK_SUITE") ?: "codecs"
internal actual fun only(): String = environment("BENCHMARK_ONLY") ?: ""
internal actual fun allocatedBytes(): Long = -1
@OptIn(ExperimentalForeignApi::class)
internal actual fun readReference(name: String): ByteArray? {
    val directory = checkNotNull(environment("BENCHMARK_REFERENCE_DIR")) { "BENCHMARK_REFERENCE_DIR is not set" }
    val file = fopen("$directory/$name", "rb") ?: return null
    try {
        fseek(file, 0, SEEK_END)
        val length = ftell(file).toInt()
        fseek(file, 0, SEEK_SET)
        val bytes = ByteArray(length)
        if (length > 0) bytes.usePinned { check(fread(it.addressOf(0), 1u, length.toULong(), file).toInt() == length) }
        return bytes
    } finally {
        fclose(file)
    }
}
internal actual fun referenceCryptoCases(input: ByteArray, key: ByteArray): List<Case> = emptyList()
internal actual fun runtime(): String = "Kotlin/Native linuxX64"
internal actual fun referenceCases(input: ByteArray, deflated: ByteArray, stored: Boolean): List<Case> = emptyList()
