package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.rpm.RpmWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter.Dependency
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter.Relation
import io.github.yuroyami.archivekodec.codec.CodecId
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [RpmWriter] writes, read by rpm 4.18's own tools, skipped when they are not installed:
 * `rpm -K --nosignature` checks the header's SHA-256 and SHA-1, the payload's SHA-256 and the
 * MD5; `rpm -qp` reads the package's fields and dependencies, `rpm -qlvp` the file list with
 * modes, owners, sizes, devices and links; and `rpm2cpio | cpio -idm` extracts the payload,
 * for each payload compression.
 */
class RpmWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val files = listOf(
        "usr/share/akw/a.txt" to LzxCabinet.sample(90_000, 1),
        "usr/share/akw/sub/b.bin" to Random(2).nextBytes(25_000),
        "usr/bin/akw" to "#!/bin/sh\necho hi\n".encodeToByteArray(),
        "usr/share/akw/empty" to ByteArray(0),
    )

    private val pkg = RpmWriter.Package("akw", "2.0", "1") {
        summary = "interop"
        description = "Written by RpmWriter."
        license = "MIT"
        url = "https://example.org/"
        requires = listOf(Dependency("bash", Relation.GREATER_OR_EQUAL, "4"))
        provides = listOf(Dependency("akw-cli"))
        conflicts = listOf(Dependency("oldakw", Relation.LESS, "2"))
    }

    private fun entries(): List<EntrySpec> = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            data(data)
            lastModified = ArchiveTime(1_650_000_000L + 3600L * i)
            mode = if (name == "usr/bin/akw") 0x1ED else 0x1A4
        }
    } + listOf(
        EntrySpec("usr/share/akw/") { type = EntryType.DIRECTORY; lastModified = ArchiveTime(1_640_000_000L) },
        EntrySpec("usr/share/akw/sub/") { type = EntryType.DIRECTORY; lastModified = ArchiveTime(1_640_000_000L) },
        EntrySpec("usr/share/akw/link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "a.txt" },
        EntrySpec("usr/share/akw/hard") { type = EntryType.HARD_LINK; linkTarget = "usr/share/akw/a.txt" },
        EntrySpec("dev/akw") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 10; deviceMinor = 200 },
    )

    private val variants = mapOf(
        "gzip" to RpmWriteOptions.DEFAULT,
        "bzip2" to RpmWriteOptions { compression = CodecId.BZIP2 },
        "xz" to RpmWriteOptions { compression = CodecId.XZ },
        "zstd" to RpmWriteOptions { compression = CodecId.ZSTD; level = 3 },
        "store" to RpmWriteOptions { compression = CodecId.STORE },
    )

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    @Feature("rpm", "write")
    @Test
    fun rpmChecksListsAndExtractsWhatTheWriterWrites() {
        if (!onPath("rpm") || !onPath("rpm2cpio") || !onPath("cpio")) return println("Skipped the RPM writer check: rpm, rpm2cpio or cpio is not installed")
        for ((label, options) in variants) {
            val dir = Files.createTempDirectory("rpm-writer").toFile()
            try {
                val rpm = File(dir, "akw.rpm")
                rpm.writeBytes(RpmWriter.write(pkg, entries(), options))
                val digests = run(dir, "rpm", "-Kv", "--nosignature", rpm.path)
                for (line in listOf("Header SHA256 digest: OK", "Header SHA1 digest: OK", "Payload SHA256 digest: OK", "MD5 digest: OK")) {
                    assertTrue(line in digests, "$label: $digests")
                }
                val fields = run(dir, "rpm", "-qp", "--qf", "%{NAME}|%{VERSION}|%{RELEASE}|%{ARCH}|%{LICENSE}|%{SUMMARY}|%{URL}|%{SIZE}\\n", rpm.path)
                assertEquals("akw|2.0|1|noarch|MIT|interop|https://example.org/|${90_000 + 25_000 + 18 + 5}", fields.trim(), label)
                val requires = run(dir, "rpm", "-qp", "--requires", rpm.path).lines()
                assertTrue("bash >= 4" in requires && "rpmlib(PayloadFilesHavePrefix) <= 4.0-1" in requires, "$label: $requires")
                val provides = run(dir, "rpm", "-qp", "--provides", rpm.path).lines()
                assertTrue("akw-cli" in provides && "akw = 2.0-1" in provides, "$label: $provides")
                assertEquals(listOf("oldakw < 2"), run(dir, "rpm", "-qp", "--conflicts", rpm.path).lines().filter { it.isNotBlank() }, label)
                val listing = run(dir, "rpm", "-qlvp", rpm.path)
                assertTrue(Regex("crw-r--r-- +1 root +root +10, 200 .* /dev/akw").containsMatchIn(listing), "$label: $listing")
                assertTrue(Regex("lrwxrwxrwx .* /usr/share/akw/link -> a.txt").containsMatchIn(listing), "$label: $listing")
                assertTrue(Regex("-rwxr-xr-x .* 18 .* /usr/bin/akw").containsMatchIn(listing), "$label: $listing")

                val into = File(dir, "x").also { it.mkdir() }
                run(into, "sh", "-c", "rpm2cpio '${rpm.path}' | cpio -idm --quiet --no-absolute-filenames --nonmatching './dev/*'")
                files.forEachIndexed { i, (name, data) ->
                    val file = File(into, name)
                    assertContentEquals(data, file.readBytes(), "$label: $name")
                    assertEquals(1_650_000_000L + 3600L * i, file.lastModified() / 1000, "$label: $name time")
                }
                assertContentEquals(files[0].second, File(into, "usr/share/akw/hard").readBytes(), "$label: hard link")
                assertEquals("a.txt", Files.readSymbolicLink(File(into, "usr/share/akw/link").toPath()).toString(), label)
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }
}
