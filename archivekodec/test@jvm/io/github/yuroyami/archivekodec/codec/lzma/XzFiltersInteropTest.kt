package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.Codecs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** `xz -d` decodes every filter and block layout our writer produces. Skipped where xz is not installed. */
class XzFiltersInteropTest {
    @Test
    fun xzDecodesEveryFilter() {
        val xz = listOf("/usr/bin/xz", "/bin/xz").map(::File).firstOrNull { it.canExecute() } ?: return
        val data = File("/bin/ls").takeIf { it.canRead() }?.readBytes()?.copyOf(200_000) ?: ByteArray(200_000) { (it * 31 % 251).toByte() }
        // RISC-V needs xz 5.6 or later.
        val riscV = ProcessBuilder(xz.path, "-H").start().inputStream.readBytes().decodeToString().contains("--riscv")
        val architectures = BranchArchitecture.entries.filter { riscV || it != BranchArchitecture.RISC_V }
        val settings = architectures.map { listOf<XzFilter>(XzFilter.Branch(it)) } +
            architectures.map { listOf<XzFilter>(XzFilter.Branch(it, it.alignment * 256)) } +
            listOf(listOf(XzFilter.Delta(1)), listOf(XzFilter.Delta(256)), listOf(XzFilter.Delta(2), XzFilter.Branch(BranchArchitecture.X86), XzFilter.Delta(7)))
        for (filters in settings) for (blockSize in listOf(0, 50_000)) {
            val stream = Codecs.XZ.compress(data, LzmaOptions { level = 1; this.filters = filters; this.blockSize = blockSize })
            val process = ProcessBuilder(xz.path, "-dc").start()
            val writer = Thread { process.outputStream.use { it.write(stream) } }.apply { start() }
            val decoded = process.inputStream.readBytes()
            writer.join()
            assertTrue(process.waitFor() == 0, "xz refused $filters, block size $blockSize: ${process.errorStream.readBytes().decodeToString()}")
            assertContentEquals(data, decoded, "$filters, block size $blockSize")
        }
    }
}
