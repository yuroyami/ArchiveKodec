package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 7-Zip tests and extracts what [SevenZipWriter] writes, for every coder, filter and option, and
 * the extracted tree equals the entries: files, empty files and directories, a symbolic link,
 * Unix modes and modification times. Skipped where `7z` is not installed. DifferentialTest runs
 * the same writer against bsdtar.
 */
class SevenZipWriterInteropTest {
    private val sevenZip = listOf("/usr/bin/7z", "/usr/bin/7zz", "/usr/bin/7za").map(::File).firstOrNull { it.canExecute() }
    private val write = SevenZipWriteOptions { codecs = Codecs.REGISTRY }

    /** These settings with every codec module bound. */
    private fun SevenZipWriteOptions.registered() = copy { codecs = Codecs.REGISTRY }

    private fun text(size: Int, seed: Int = 0): ByteArray {
        val words = listOf("alpha", "beta", "gamma", "delta", "lorem", "ipsum", "seven", "zip", "kotlin", "archive\n")
        val out = StringBuilder()
        var i = seed
        while (out.length < size) { out.append(words[(i * 7 + i / 3) % words.size]).append(' '); i++ }
        return out.substring(0, size).encodeToByteArray()
    }

    /** Real executables where the machine has them, so BCJ and BCJ2 meet real calls and jumps. */
    private val executable: ByteArray by lazy {
        listOf("/usr/bin/gzip", "/bin/ls", "/usr/bin/grep").map(::File).firstOrNull { it.canRead() }?.readBytes() ?: Random(9).nextBytes(60_000)
    }

    private val streamed = text(40_000, 9)

    // File names reach this JVM in the platform encoding; a non-UTF-8 locale cannot show 7-Zip's.
    private val unicodeName = if (System.getProperty("sun.jnu.encoding") == "UTF-8") "ünïcødé ☃.txt" else "unicode.txt"
    private val big = ByteArray(1_500_000) { (it / 1000 + it % 7).toByte() } + Random(5).nextBytes(300_000)

    private fun corpus(withBig: Boolean = false): List<EntrySpec> = buildList {
        add(EntrySpec.directory("top/") { lastModified = ArchiveTime(1_700_000_000); mode = 0x1ED })
        add(EntrySpec.file("top/readme.txt", text(5000)) {
            lastModified = ArchiveTime(1_700_000_100, 123_456_700); created = ArchiveTime(1_600_000_000); lastAccessed = ArchiveTime(1_700_000_200)
            mode = 0x1A4
        })
        add(EntrySpec.file("top/empty.bin", ByteArray(0)) { lastModified = ArchiveTime(1_700_000_000) })
        add(EntrySpec.file("top/random.bin", Random(1).nextBytes(20_000)))
        add(EntrySpec.file("top/program", executable) { windowsAttributes = 0x20 })
        add(EntrySpec.directory("top/empty dir"))
        add(EntrySpec.file("top/sub/$unicodeName", text(300, 3)) { lastModified = ArchiveTime(1_000_000_000) })
        add(EntrySpec.symbolicLink("top/link", "readme.txt"))
        add(EntrySpec("top/streamed.txt") { data(ByteSource.of(streamed), streamed.size.toLong()) })
        add(EntrySpec.file("top/a.txt", text(10, 1)))
        add(EntrySpec.file("top/b.txt", text(11, 2)))
        if (withBig) add(EntrySpec.file("top/big.bin", big))
    }

    private class Case(val name: String, val options: SevenZipWriteOptions, val big: Boolean = false, val entries: List<EntrySpec>? = null, val needs7Zip: Int = 0)

    private fun cases(): List<Case> = buildList {
        fun case(name: String, big: Boolean = false, entries: List<EntrySpec>? = null, needs7Zip: Int = 0, configure: SevenZipWriteOptions.Builder.() -> Unit) =
            add(Case(name, SevenZipWriteOptions(configure), big, entries, needs7Zip))
        val fast = LzmaOptions { level = 0 }
        case("copy") { methods = listOf(SevenZipCoder.COPY); solid = false; compressHeaders = false }
        case("copy solid") { methods = listOf(SevenZipCoder.COPY) }
        case("lzma") { methods = listOf(SevenZipCoder.lzma()); solid = false }
        case("lzma solid") { methods = listOf(SevenZipCoder.lzma()) }
        case("lzma2") { }
        case("lzma2 plain header") { compressHeaders = false }
        case("lzma level 0, big", big = true) { methods = listOf(SevenZipCoder.lzma(fast)) }
        case("lzma2 level 0, big", big = true) { methods = listOf(SevenZipCoder.lzma2(fast)) }
        case("ppmd") { methods = listOf(SevenZipCoder.ppmd()) }
        case("ppmd level 1, big", big = true) { methods = listOf(SevenZipCoder.ppmd(PpmdOptions { level = 1 })) }
        case("bzip2") { methods = listOf(SevenZipCoder.bzip2()) }
        case("bzip2, big", big = true) { methods = listOf(SevenZipCoder.bzip2()) }
        case("deflate") { methods = listOf(SevenZipCoder.deflate()) }
        case("deflate64") { methods = listOf(SevenZipCoder.deflate64()) }
        case("delta") { methods = listOf(SevenZipCoder.delta(4), SevenZipCoder.lzma2()) }
        for (architecture in BranchArchitecture.entries) {
            case("$architecture", needs7Zip = if (architecture == BranchArchitecture.RISC_V) 24 else 0) {
                methods = listOf(SevenZipCoder.branch(architecture), SevenZipCoder.lzma2())
            }
        }
        case("ARM64 start offset") { methods = listOf(SevenZipCoder.branch(BranchArchitecture.ARM64, 4096), SevenZipCoder.lzma()) }
        case("x86 delta") { methods = listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.delta(2), SevenZipCoder.lzma2()) }
        case("three filters") { methods = listOf(SevenZipCoder.delta(1), SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.delta(3), SevenZipCoder.ppmd()) }
        case("bcj2") { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()) }
        case("bcj2 lzma per file") { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma()); solid = false }
        case("bcj2 copy") { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.COPY) }
        case("solid by count") { solidBlockFiles = 2 }
        case("solid by size") { solidBlockSize = 30_000 }
        case("aes") { password = PASSWORD.toCharArray(); keyDerivationPower = 12 }
        case("aes headers") { password = PASSWORD.toCharArray(); encryptHeaders = true }
        case("aes plain headers") { password = PASSWORD.toCharArray(); encryptHeaders = true; compressHeaders = false; keyDerivationPower = 0 }
        case("aes copy") { password = PASSWORD.toCharArray(); methods = listOf(SevenZipCoder.COPY); solid = false; keyDerivationPower = 12 }
        case("aes bcj2") { password = PASSWORD.toCharArray(); encryptHeaders = true; methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()); keyDerivationPower = 12 }
        case("empty", entries = emptyList()) { }
        case("only directories", entries = listOf(EntrySpec.directory("d"), EntrySpec.directory("d/e/"), EntrySpec.file("d/z", ByteArray(0)))) { }
        case("per-entry methods", entries = listOf(
            EntrySpec.file("m/store", text(3000)) { method = CodecId.STORE },
            EntrySpec.file("m/lzma", text(3000, 1)) { method = CodecId.LZMA },
            EntrySpec.file("m/ppmd", text(3000, 2)) { method = CodecId.PPMD; options = LevelOptions(9) },
            EntrySpec.file("m/bzip2", text(3000, 3)) { method = CodecId.BZIP2 },
            EntrySpec.file("m/deflate", text(3000, 4)) { method = CodecId.DEFLATE },
            EntrySpec.file("m/deflate64", text(3000, 5)) { method = CodecId.DEFLATE64 },
            EntrySpec.file("m/default", text(3000, 6)),
        )) { }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val output = process.inputStream.readBytes().decodeToString()
        if (!process.waitFor(5, TimeUnit.MINUTES)) { process.destroyForcibly(); fail("timed out: ${command.joinToString(" ")}") }
        if (process.exitValue() != 0) throw IllegalStateException("exit ${process.exitValue()}: $output")
        return output
    }

    private fun majorVersion(tool: File): Int =
        Regex("""7-Zip(?: \(a\))?(?: \[64\])? (\d+)\.""").find(run(tool.path, "i").lineSequence().take(5).joinToString("\n"))?.groupValues?.get(1)?.toInt() ?: 0

    /** What differs between [dir], as 7-Zip extracted it, and [entries]; empty when they agree. */
    private fun differences(dir: File, entries: List<EntrySpec>): List<String> {
        val problems = ArrayList<String>()
        val expectedPaths = entries.map { it.name.trimEnd('/') }.toSet()
        val found = dir.walkTopDown().filter { it != dir }.map { it.relativeTo(dir).invariantSeparatorsPath }.toSet()
        // Parents of entries are created even when they are not entries.
        val parents = expectedPaths.flatMap { path -> path.split('/').runningReduce { a, b -> "$a/$b" }.dropLast(1) }.toSet()
        if (found != expectedPaths + parents) problems += "tree: extra ${found - expectedPaths - parents}, missing ${expectedPaths + parents - found}"
        for (entry in entries) {
            val file = File(dir, entry.name.trimEnd('/'))
            val path = file.toPath()
            when (entry.type) {
                EntryType.DIRECTORY -> if (!file.isDirectory) problems += "${entry.name}: not a directory"
                EntryType.SYMBOLIC_LINK -> if (!Files.isSymbolicLink(path) || Files.readSymbolicLink(path).toString() != entry.linkTarget) problems += "${entry.name}: not a link to ${entry.linkTarget}"
                else -> {
                    val want = if (entry.isStreamed) streamed else entry.data!!
                    if (!file.isFile || !file.readBytes().contentEquals(want)) problems += "${entry.name}: different contents"
                }
            }
            if (entry.type == EntryType.FILE) {
                entry.lastModified?.let {
                    val nanos = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).to(TimeUnit.NANOSECONDS)
                    if (nanos != it.epochSeconds * 1_000_000_000 + it.nanoseconds) problems += "${entry.name}: modified at $nanos ns, not $it"
                }
                entry.mode?.let {
                    val mode = Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int
                    if (mode and 0xFFF != it) problems += "${entry.name}: mode ${mode.toString(8)}, not ${it.toString(8)}"
                }
            }
        }
        return problems
    }

    @Test
    @Feature("7z", "write")
    @Feature("7z", "write-solid")
    @Feature("7z", "write-header-compression")
    @Feature("7z", "write-entries")
    @Feature("7z", "write-coders")
    @Feature("7z", "write-filters")
    @Feature("7z", "write-bcj2")
    @Feature("7z", "write-aes")
    @Feature("7z", "write-header-encryption")
    fun sevenZipTestsAndExtractsEveryOption() {
        val tool = sevenZip ?: return
        val version = majorVersion(tool)
        val failures = ArrayList<String>()
        val scratch = Files.createTempDirectory("7zwriter").toFile()
        try {
            for (case in cases()) {
                val entries = case.entries ?: corpus(case.big)
                val archive = File(scratch, "a.7z").apply { writeBytes(SevenZipWriter.write(entries, case.options.registered())) }
                val out = File(scratch, "out").apply { deleteTreeNoFollow(); mkdirs() }
                val password = "-p" + (case.options.password?.concatToString() ?: "")
                try {
                    run(tool.path, "t", "-bd", password, archive.path)
                    run(tool.path, "x", "-bd", "-y", password, "-o${out.path}", archive.path)
                    if (version < case.needs7Zip) failures += "${case.name}: 7-Zip $version passes now; lower its version mark"
                    else failures += differences(out, entries).map { "${case.name}: $it" }
                } catch (error: IllegalStateException) {
                    if (version >= case.needs7Zip) failures += "${case.name}: ${error.message}"
                }
            }
        } finally {
            scratch.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail("${failures.size} 7-Zip failures:\n" + failures.joinToString("\n"))
    }

    @Test
    @Feature("7z", "write-bcj2")
    @Feature("7z", "write-aes")
    fun sevenZipListsTheCodersAsItWritesThem() {
        val tool = sevenZip ?: return
        val scratch = Files.createTempDirectory("7zwriter").toFile()
        try {
            val expected = listOf(
                SevenZipWriteOptions { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()) } to Regex("""Method = LZMA2:\S+ LZMA:\S+ BCJ2"""),
                SevenZipWriteOptions { password = PASSWORD.toCharArray(); keyDerivationPower = 12 } to Regex("""Method = LZMA2:\S+ 7zAES:12"""),
                SevenZipWriteOptions { methods = listOf(SevenZipCoder.delta(4), SevenZipCoder.ppmd()) } to Regex("""Method = Delta:4 PPMD:o6:mem\S+"""),
                SevenZipWriteOptions { methods = listOf(SevenZipCoder.branch(BranchArchitecture.ARM64, 4096), SevenZipCoder.lzma()) } to Regex("""Method = ARM64:4096 LZMA:\S+"""),
                SevenZipWriteOptions { solidBlockFiles = 2 } to Regex("""Solid = \+\nBlocks = 4\n"""),
            )
            for ((options, pattern) in expected) {
                val archive = File(scratch, "a.7z").apply { writeBytes(SevenZipWriter.write(corpus(), options.registered())) }
                val listing = run(tool.path, "l", "-slt", "-p$PASSWORD", archive.path)
                assertTrue(pattern.containsMatchIn(listing), "$pattern not in:\n$listing")
            }
            // A plain header names the folders' methods for each file.
            val archive = File(scratch, "a.7z").apply { writeBytes(SevenZipWriter.write(corpus(), SevenZipWriteOptions { compressHeaders = false; solid = false }.registered())) }
            val files = run(tool.path, "l", "-slt", archive.path).substringAfter("----------\n")
            assertEquals(8, Regex("""Method = LZMA2:""").findAll(files).count())
        } finally {
            scratch.deleteTreeNoFollow()
        }
    }

    @Test
    @Feature("7z", "write-zstd")
    fun bsdtarExtractsZstdFolders() {
        // Stock 7-Zip has no zstd coder; libarchive 3.6 and later read 7-Zip-zstd's.
        val bsdtar = listOf("/usr/bin/bsdtar", "/usr/local/bin/bsdtar").map(::File).firstOrNull { it.canExecute() }
            ?: return println("Skipped the 7z zstd check: bsdtar not installed")
        val scratch = Files.createTempDirectory("7zzstd").toFile()
        try {
            for ((name, options) in listOf(
                "solid" to SevenZipWriteOptions { methods = listOf(SevenZipCoder.zstd()) },
                "per file, level 19" to SevenZipWriteOptions { methods = listOf(SevenZipCoder.zstd(LevelOptions(19))); solid = false },
                "x86, big" to SevenZipWriteOptions { methods = listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.zstd()) },
            )) {
                val entries = corpus(withBig = name.endsWith("big"))
                val archive = File(scratch, "a.7z").apply { writeBytes(SevenZipWriter.write(entries, options.registered())) }
                val out = File(scratch, "out").apply { deleteTreeNoFollow(); mkdirs() }
                run(bsdtar.path, "-xf", archive.path, "-C", out.path)
                assertEquals(emptyList(), differences(out, entries), name)
                // And it reads back here.
                ArchiveKodec.open(archive.readBytes()).use { reader ->
                    for (entry in reader.entries()) if (!entry.isDirectory && !entry.isSymbolicLink) reader.read(entry)
                    assertTrue(reader.entries().any { it.codec == CodecId.ZSTD }, name)
                }
            }
        } finally {
            scratch.deleteTreeNoFollow()
        }
    }

    private companion object {
        // ASCII: arguments reach 7-Zip in the platform encoding. SevenZipWriterTest reads back non-ASCII ones.
        const val PASSWORD = "secret"
    }
}
