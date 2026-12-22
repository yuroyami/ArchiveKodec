package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter.Compression
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateStrategy
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.lzma.XzFilter
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The SquashFS writer against squashfs-tools: `unsquashfs` extracts what every compressor writes,
 * `unsquashfs -stat` names the compressor options as `mksquashfs` would have set them, and
 * `unsquashfs -lln` lists an image of ours as it lists the image `mksquashfs -reproducible` makes
 * of the extracted tree.
 *
 * Devices, owners and extended attributes need root to extract, so without root the tree leaves
 * them out and the listing check is skipped. It runs when unsquashfs (and, for the listing,
 * mksquashfs) is on the PATH; with ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential job, a
 * missing unsquashfs fails it.
 */
class SquashfsWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val unsquashfs: Boolean by lazy {
        val found = onPath("unsquashfs")
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("unsquashfs is not installed")
        found
    }

    private val root = System.getProperty("user.name") == "root"

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(300, TimeUnit.SECONDS), "${command.joinToString(" ")} timed out")
        assertEquals(0, process.exitValue(), "${command.joinToString(" ")}: $log")
        return log
    }

    private val text = (0 until 3000).joinToString("") { "line ${it * 7919 % 1000} of the SquashFS interop test\n" }.encodeToByteArray()
    private val noise = Random(11).nextBytes(300_000)
    private val sparse = ByteArray(600_000).also { it.fill(3, 200_000, 200_500) }
    private val time = ArchiveTime(1_700_000_000)

    private fun entries(): List<EntrySpec> = buildList {
        add(EntrySpec.directory("./") { mode = 0x1ED; lastModified = time })
        add(EntrySpec.directory("dir") { mode = 0x1C0; lastModified = time })
        add(EntrySpec.file("dir/hello.txt", "hello\n".encodeToByteArray()) { lastModified = time })
        add(EntrySpec.file("text.txt", text) { mode = 0x1A4; lastModified = time })
        add(EntrySpec.file("copy.txt", text) { lastModified = time })
        add(EntrySpec.file("noise.bin", noise) { mode = 0x1ED; lastModified = time })
        add(EntrySpec.file("sparse.bin", sparse) { lastModified = time })
        add(EntrySpec.file("empty", ByteArray(0)) { lastModified = time })
        add(EntrySpec("streamed.txt") { data(ByteSource.of(text.copyOf(70_000)), 70_000); lastModified = time })
        add(EntrySpec.symbolicLink("link", "dir/hello.txt") { lastModified = time })
        add(EntrySpec.file("small.txt", "small\n".encodeToByteArray()) { lastModified = time })
        add(EntrySpec.hardLink("hard.txt", "small.txt"))
        add(EntrySpec("fifo") { type = EntryType.FIFO; mode = 0x180; lastModified = time })
        for (i in 0 until 600) add(EntrySpec.file("many/file_${i.toString().padStart(4, '0')}", "$i\n".encodeToByteArray()) { lastModified = time })
        if (root) {
            add(EntrySpec.file("owned.txt", "owned\n".encodeToByteArray()) { uid = 1000; gid = 100; lastModified = time })
            add(EntrySpec("chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3; lastModified = time })
            add(EntrySpec("blk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 259; deviceMinor = 70_000; lastModified = time })
            add(EntrySpec.file("x.txt", "xattrs\n".encodeToByteArray()) {
                xattrs = mapOf("user.comment" to "hi".encodeToByteArray(), "trusted.k" to byteArrayOf(0, 1, 2)); lastModified = time
            })
        }
    }

    private fun settings(block: SquashfsWriteOptions.Builder.() -> Unit) = SquashfsWriteOptions(block)

    private val configurations: List<Pair<String, SquashfsWriteOptions>> by lazy {
        Compression.entries.map { compression -> compression.name.lowercase() to settings { this.compression = compression } } + listOf(
            "gzip 6, window 12, filtered" to settings {
                compressorOptions = DeflateOptions { level = 6; windowBits = 12; strategy = DeflateStrategy.FILTERED }
            },
            "xz with x86 and arm filters, 4 KiB blocks" to settings {
                compression = Compression.XZ; blockSize = 4096
                compressorOptions = LzmaOptions { filters = listOf(XzFilter.Branch(BranchArchitecture.X86), XzFilter.Branch(BranchArchitecture.ARM)) }
            },
            "lz4 hc" to settings { compression = Compression.LZ4; compressorOptions = Lz4Options { level = 9 } },
            "zstd 3, 1 MiB blocks" to settings { compression = Compression.ZSTD; compressorOptions = ZstdOptions { level = 3 }; blockSize = 1 shl 20 },
            "always fragments" to settings { blockSize = 8192; alwaysFragments = true },
            "uncompressed, no fragments" to settings {
                compressMetadata = false; compressData = false; compressFragments = false; fragments = false; sparse = false; exportTable = false
            },
        )
    }

    private fun checkExtracted(out: File, label: String) {
        fun file(name: String) = File(out, name)
        assertContentEquals(text, file("text.txt").readBytes(), label)
        assertContentEquals(text, file("copy.txt").readBytes(), label)
        assertContentEquals(noise, file("noise.bin").readBytes(), label)
        assertContentEquals(sparse, file("sparse.bin").readBytes(), label)
        assertContentEquals(text.copyOf(70_000), file("streamed.txt").readBytes(), label)
        assertEquals(0L, file("empty").length(), label)
        assertEquals("dir/hello.txt", Files.readSymbolicLink(file("link").toPath()).toString(), label)
        assertEquals(Files.getAttribute(file("small.txt").toPath(), "unix:ino"), Files.getAttribute(file("hard.txt").toPath(), "unix:ino"), label)
        assertEquals(2, Files.getAttribute(file("small.txt").toPath(), "unix:nlink"), label)
        assertTrue(Files.getAttribute(file("fifo").toPath(), "unix:mode", LinkOption.NOFOLLOW_LINKS).let { (it as Int) and 0xF000 == 0x1000 }, label)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file("dir").toPath())), label)
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(file("noise.bin").toPath())), label)
        assertEquals(1_700_000_000_000L, file("text.txt").lastModified(), label)
        assertEquals(600, file("many").list()!!.size, label)
        assertEquals("599\n", file("many/file_0599").readText(), label)
        if (root) {
            assertEquals(1000, Files.getAttribute(file("owned.txt").toPath(), "unix:uid"), label)
            assertEquals(100, Files.getAttribute(file("owned.txt").toPath(), "unix:gid"), label)
            val blk = Files.getAttribute(file("blk").toPath(), "unix:rdev") as Long
            assertEquals(259L to 70_000L, ((blk ushr 8) and 0xFFF) to ((blk and 0xFF) or ((blk ushr 12) and 0xFFF00)), label)
        }
    }

    @Test
    @Feature("squashfs", "write-compressors")
    @Feature("squashfs", "write-fragments")
    @Feature("squashfs", "write-special-files")
    @Feature("squashfs", "write-directory-index")
    fun unsquashfsExtractsWhatEveryCompressorWrites() {
        if (!unsquashfs) return println("Skipped the unsquashfs check: not installed")
        val work = Files.createTempDirectory("archivekodec-squashfs").toFile()
        try {
            for ((k, configuration) in configurations.withIndex()) {
                val (label, settings) = configuration
                val image = File(work, "$k.sq").apply { writeBytes(SquashfsWriter.write(entries(), settings)) }
                val out = File(work, "out$k")
                run("unsquashfs", "-no-xattrs", "-d", out.path, image.path)
                checkExtracted(out, label)
                out.deleteTreeNoFollow()
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }

    @Test
    @Feature("squashfs", "write-xattrs")
    fun unsquashfsRestoresTheExtendedAttributes() {
        if (!unsquashfs) return println("Skipped the unsquashfs check: not installed")
        if (!root) return println("Skipped the xattr check: extracting trusted.* needs root")
        val work = Files.createTempDirectory("archivekodec-squashfs").toFile()
        try {
            for (compression in Compression.entries) {
                val image = File(work, "x.sq").apply { writeBytes(SquashfsWriter.write(entries(), settings { this.compression = compression })) }
                val out = File(work, "out")
                run("unsquashfs", "-d", out.path, image.path)
                checkExtracted(out, compression.name)
                val view = Files.getFileAttributeView(File(out, "x.txt").toPath(), UserDefinedFileAttributeView::class.java)
                if (view != null && "comment" in view.list()) {
                    val value = ByteBuffer.allocate(view.size("comment")).also { view.read("comment", it) }
                    assertContentEquals("hi".encodeToByteArray(), value.array(), compression.name)
                } else {
                    fail("${compression.name}: user.comment was not restored")
                }
                out.deleteTreeNoFollow()
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }

    @Test
    @Feature("squashfs", "write-compressors")
    fun unsquashfsStatNamesTheCompressorOptions() {
        if (!unsquashfs) return println("Skipped the unsquashfs check: not installed")
        val work = Files.createTempDirectory("archivekodec-squashfs").toFile()
        try {
            val small = listOf(EntrySpec.file("a", text))
            fun stat(settings: SquashfsWriteOptions): String {
                val image = File(work, "s.sq").apply { writeBytes(SquashfsWriter.write(small, settings)) }
                return run("unsquashfs", "-stat", image.path)
            }
            val expected = listOf(
                settings { compressorOptions = DeflateOptions { level = 6; windowBits = 12; strategy = DeflateStrategy.FILTERED } } to
                    listOf("Compression gzip", "compression-level 6", "window-size 12", "Strategies selected: filtered"),
                settings { compression = Compression.LZO } to listOf("Compression lzo", "algorithm lzo1x_1"),
                settings { compression = Compression.LZMA; blockSize = 65_536 } to listOf("Compression lzma", "Block size 65536"),
                settings {
                    compression = Compression.XZ
                    compressorOptions = LzmaOptions { filters = listOf(XzFilter.Branch(BranchArchitecture.X86), XzFilter.Branch(BranchArchitecture.ARM)) }
                } to listOf("Compression xz", "Dictionary size 131072", "Filters selected: x86, arm"),
                settings { compression = Compression.LZ4; compressorOptions = Lz4Options { level = 9 } } to
                    listOf("Compression lz4", "High Compression option specified (-Xhc)"),
                settings { compression = Compression.ZSTD; compressorOptions = ZstdOptions { level = 3 } } to listOf("Compression zstd", "compression-level 3"),
                settings { modificationTime = 1_234_567_890; padding = false; exportTable = false } to
                    listOf("Filesystem is not exportable via NFS", "Number of inodes 2"),
            )
            for ((settings, lines) in expected) {
                val stat = stat(settings)
                for (line in lines) assertTrue(line in stat, "$line in\n$stat")
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }

    /** As root, `mksquashfs -reproducible` of the tree unsquashfs extracts makes an image that lists as ours does. */
    @Test
    @Feature("squashfs", "write-reproducible")
    fun theListingMatchesMksquashfs() {
        if (!unsquashfs) return println("Skipped the unsquashfs check: not installed")
        if (!onPath("mksquashfs") || !root) return println("Skipped the listing check: it needs mksquashfs and root")
        val work = Files.createTempDirectory("archivekodec-squashfs").toFile()
        try {
            val ours = File(work, "ours.sq").apply { writeBytes(SquashfsWriter.write(entries(), settings { })) }
            val tree = File(work, "tree")
            run("unsquashfs", "-d", tree.path, ours.path)
            val theirs = File(work, "theirs.sq")
            run("mksquashfs", tree.path, theirs.path, "-noappend", "-reproducible", "-mkfs-time", "0", "-quiet", "-no-progress")
            fun listing(image: File) = run("unsquashfs", "-lln", "-d", "root", image.path).lines().filter { it.startsWith("d") || it.startsWith("-") || it.startsWith("l") || it.startsWith("c") || it.startsWith("b") || it.startsWith("p") || it.startsWith("s") }
            assertEquals(listing(theirs), listing(ours))
            fun stat(image: File) = run("unsquashfs", "-stat", image.path).lines().filter { it.startsWith("Number of") }
            assertEquals(stat(theirs), stat(ours))
            SquashfsReader(ByteArrayRandomAccessSource(theirs.readBytes())).use { theirReader ->
                SquashfsReader(ByteArrayRandomAccessSource(ours.readBytes())).use { ourReader ->
                    assertEquals(theirReader.entries().map { it.name }, ourReader.entries().map { it.name })
                }
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }
}
