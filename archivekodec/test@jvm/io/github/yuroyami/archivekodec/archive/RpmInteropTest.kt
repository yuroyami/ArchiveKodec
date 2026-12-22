package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * RPM against rpm's own tools: rpmbuild writes one package of text, noise, an empty file,
 * directories, a symbolic link, a hard link, a setuid file, a `%config` file and a ghost, with
 * every payload compressor it offers (gzip, bzip2, xz, LZMA, zstd and none) and with MD5 and
 * SHA-256 file digests, and its source package; each reads here as `rpm2cpio | cpio -idm`
 * extracts it, whole, streamed and in one [ArchiveReader.readEach] pass.
 *
 * It runs when rpmbuild, rpm2cpio and cpio are on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1,
 * as in CI's differential job, a missing one fails it.
 */
class RpmInteropTest {
    private val tools: Boolean by lazy {
        val path = System.getenv("PATH").split(File.pathSeparator)
        val missing = listOf("rpmbuild", "rpm2cpio", "cpio").filter { tool -> path.none { File(it, tool).canExecute() } }
        if (missing.isNotEmpty() && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("$missing not installed")
        missing.isEmpty()
    }

    private val canterbury = javaClass.classLoader.getResource("canterbury/README.md")!!.let { File(it.toURI()).parentFile }

    private fun run(dir: File, vararg command: String) {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(300, TimeUnit.SECONDS), "${command.joinToString(" ")} timed out")
        assertEquals(0, process.exitValue(), "${command.joinToString(" ")}: $log")
    }

    private fun spec(sources: File) = """
        Name: akinterop
        Version: 1.0
        Release: 1
        Summary: interop
        License: MIT
        BuildArch: noarch
        %description
        interop
        %install
        mkdir -p %{buildroot}/usr/share/akinterop/sub %{buildroot}/usr/bin %{buildroot}/etc %{buildroot}/var/empty
        cp ${sources.path}/alice29.txt ${sources.path}/xargs.1 %{buildroot}/usr/share/akinterop/
        head -c 300000 /dev/urandom > %{buildroot}/usr/share/akinterop/noise.bin
        seq 1 20000 > %{buildroot}/usr/share/akinterop/sub/numbers.txt
        ln %{buildroot}/usr/share/akinterop/sub/numbers.txt %{buildroot}/usr/share/akinterop/sub/hard.txt
        : > %{buildroot}/usr/share/akinterop/empty
        printf '#!/bin/sh\necho hi\n' > %{buildroot}/usr/bin/akinterop
        ln -s ../share/akinterop/xargs.1 %{buildroot}/usr/bin/akinterop-link
        printf 'key=value\n' > %{buildroot}/etc/akinterop.conf
        %files
        /usr/share/akinterop
        %attr(4755,root,root) /usr/bin/akinterop
        /usr/bin/akinterop-link
        %config(noreplace) /etc/akinterop.conf
        %dir /var/empty
        %ghost /var/log/akinterop.log
    """.trimIndent() + "\n"

    @Feature("rpm", "header")
    @Feature("rpm", "compressors")
    @Feature("rpm", "digests")
    @Feature("rpm", "links")
    @Test
    fun everyPayloadReadsAsRpm2cpioExtracts() {
        if (!tools) return println("Skipped the rpm check: rpmbuild, rpm2cpio or cpio is not installed")
        val work = Files.createTempDirectory("archivekodec-rpm").toFile()
        try {
            val specFile = File(work, "akinterop.spec").apply { writeText(spec(canterbury)) }
            val packages = ArrayList<File>()
            val payloads = listOf("w9.gzdio", "w9.bzdio", "w6.xzdio", "w6.lzdio", "w19.zstdio", "w.ufdio")
            for ((k, payload) in (payloads.map { it to 8 } + listOf(1, 9, 10, 11).map { "w9.gzdio" to it }).withIndex()) {
                val top = File(work, "top$k")
                run(work, "rpmbuild", "--define", "_topdir ${top.path}", "--define", "_binary_payload ${payload.first}",
                    "--define", "_binary_filedigest_algorithm ${payload.second}", "-bb", specFile.path)
                packages += File(top, "RPMS/noarch").listFiles()!!.single()
                if (k == 0) {
                    run(work, "rpmbuild", "--define", "_topdir ${top.path}", "-bs", specFile.path)
                    packages += File(top, "SRPMS").listFiles()!!.single()
                }
            }
            for ((k, rpm) in packages.withIndex()) {
                val out = File(work, "out$k").apply { mkdirs() }
                run(out, "sh", "-c", "rpm2cpio '${rpm.path}' | cpio -idm --quiet")
                val bytes = rpm.readBytes()
                ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)).use { assertEquals(ArchiveFormat.RPM, it.format) }
                RpmReader(ByteArrayRandomAccessSource(bytes)).use { reader ->
                    val entries = reader.entries()
                    val files = out.walk().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }.map { it.relativeTo(out).invariantSeparatorsPath }.toSet()
                    assertEquals(files, entries.filter { !it.isDirectory && !it.isSymbolicLink }.map { it.name }.toSet(), rpm.name)
                    val each = HashMap<String, ByteArrayOutputStream>()
                    reader.readEach(entries, object : EntrySinks {
                        override fun open(entry: ArchiveEntry): ByteSink = ByteArrayOutputStream().let { b -> each[entry.name] = b; ByteSink { x, o, n -> b.write(x, o, n) } }
                    })
                    for (entry in entries) {
                        val whole = reader.read(entry)
                        val streamed = ByteArrayOutputStream()
                        assertEquals(whole.size.toLong(), reader.read(entry, ByteSink { b, o, n -> streamed.write(b, o, n) }, reader.limits))
                        assertContentEquals(whole, streamed.toByteArray(), "${rpm.name} ${entry.name} streamed")
                        assertContentEquals(whole, each.getValue(entry.name).toByteArray(), "${rpm.name} ${entry.name} readEach")
                        val file = File(out, entry.name)
                        when {
                            entry.isDirectory -> assertTrue(file.isDirectory, "${rpm.name} ${entry.name}")
                            entry.isSymbolicLink -> assertEquals(Files.readSymbolicLink(file.toPath()).toString(), entry.linkTarget)
                            else -> {
                                assertContentEquals(file.readBytes(), whole, "${rpm.name} ${entry.name}")
                                assertEquals(file.lastModified() / 1000, entry.lastModifiedEpochSeconds, "${rpm.name} ${entry.name}")
                            }
                        }
                    }
                    if (!rpm.name.endsWith(".src.rpm")) {
                        assertEquals(0x89ED, entries.single { it.name == "usr/bin/akinterop" }.unixMode)
                        assertTrue(entries.none { it.name.endsWith("akinterop.log") }, "a ghost is in no payload")
                    }
                }
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }
}
