package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.hex
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipStreamWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The 7z writer (design/stage-6-symmetry.md, step 5): every coder and option read back by
 * [SevenZipReader], golden hashes, and the refusals. SevenZipWriterInteropTest and
 * DifferentialTest check the same archives against 7-Zip and bsdtar.
 */
class SevenZipWriterTest {
    private val write = ArchiveWriteOptions { codecs = Codecs.REGISTRY }

    private fun sha256(bytes: ByteArray): String = Sha256().apply { update(bytes) }.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun text(size: Int, seed: Int = 0): ByteArray {
        val words = listOf("alpha", "beta", "gamma", "delta", "lorem", "ipsum", "seven", "zip", "kotlin", "archive\n")
        val out = StringBuilder()
        var i = seed
        while (out.length < size) { out.append(words[(i * 7 + i / 3) % words.size]).append(' '); i++ }
        return out.substring(0, size).encodeToByteArray()
    }

    /** x86-like code: E8 and E9 with small relative targets between filler, so BCJ and BCJ2 convert. */
    private fun code(size: Int): ByteArray {
        val random = Random(99)
        val out = ByteArray(size)
        var i = 0
        while (i < size - 5) {
            when (random.nextInt(8)) {
                0 -> { out[i] = 0xE8.toByte(); val t = random.nextInt(-0x800, 0x800); for (k in 0 until 4) out[i + 1 + k] = (t ushr (8 * k)).toByte(); i += 5 }
                1 -> { out[i] = 0xE9.toByte(); val t = random.nextInt(0x10000); for (k in 0 until 4) out[i + 1 + k] = (t ushr (8 * k)).toByte(); i += 5 }
                else -> { out[i] = (0x40 + random.nextInt(16)).toByte(); i++ }
            }
        }
        return out
    }

    private val streamedText = text(40_000, 9)

    /** The data of entries given as sources, by name, since a source is read once. */
    private val streamed = HashMap<String, ByteArray>().apply { put("top/streamed.txt", streamedText) }

    private fun corpus(): List<EntrySpec> = listOf(
        EntrySpec.directory("top/") { lastModified = ArchiveTime(1_700_000_000); mode = 0x1ED },
        EntrySpec.file("top/readme.txt", text(5000)) {
            lastModified = ArchiveTime(1_700_000_100, 123_456_789); created = ArchiveTime(1_600_000_000); lastAccessed = ArchiveTime(1_700_000_200)
            mode = 0x1A4
        },
        EntrySpec.file("top/empty.bin", ByteArray(0)) { lastModified = ArchiveTime(1_700_000_000) },
        EntrySpec.file("top/random.bin", Random(1).nextBytes(20_000)),
        EntrySpec.file("top/code.exe", code(70_000)) { windowsAttributes = 0x21 },
        EntrySpec.directory("top/empty dir"),
        EntrySpec.file("top/sub/ünïcødé ☃.txt", text(300, 3)) { lastModified = ArchiveTime(-11_644_473_600) },
        EntrySpec.symbolicLink("top/link", "readme.txt"),
        EntrySpec("top/streamed.txt") { data(ByteSource.of(streamedText), streamedText.size.toLong()) },
        EntrySpec.file("top/a.txt", text(10, 1)),
        EntrySpec.file("top/b.txt", text(11, 2)),
    )

    /** Random bytes from a counter, so encrypted archives are reproducible. */
    @OptIn(ArchiveKodecImplementationApi::class)
    private class FixedRandom : CryptoProvider by BuiltInCryptoProvider {
        private var counter = 0
        override fun randomBytes(count: Int): ByteArray = ByteArray(count) { (counter++ * 37 + 11).toByte() }
    }

    private fun options(configure: SevenZipWriteOptions.Builder.() -> Unit) = SevenZipWriteOptions(configure)

    private fun reader(bytes: ByteArray, password: String? = null) = SevenZipReader(
        ByteArrayRandomAccessSource(bytes),
        ArchiveOpenOptions {
            codecs = Codecs.REGISTRY
            if (password != null) this.password = ArchivePasswordProvider.of(password)
        },
    )

    /** The bytes a reader should give for [spec]. */
    private fun expected(spec: EntrySpec): ByteArray = when (spec.type) {
        EntryType.FILE -> if (spec.isStreamed) streamed.getValue(spec.name) else spec.data!!
        EntryType.SYMBOLIC_LINK -> spec.linkTarget!!.encodeToByteArray()
        else -> ByteArray(0)
    }

    /** Read [bytes] back and compare every entry with [specs]; returns the folders decoded. */
    private fun assertReadsBack(bytes: ByteArray, specs: List<EntrySpec>, password: String? = null, what: String = ""): Int = reader(bytes, password).use { reader ->
        val entries = reader.entries()
        assertEquals(specs.map { it.name.trimEnd('/') }, entries.map { it.name }, what)
        for ((spec, entry) in specs.zip(entries)) {
            val context = "$what ${entry.name}"
            assertContentEquals(expected(spec), reader.read(entry), context)
            assertEquals(spec.type == EntryType.DIRECTORY, entry.isDirectory, context)
            assertEquals(spec.type == EntryType.SYMBOLIC_LINK, entry.isSymbolicLink, context)
            spec.lastModified?.let { assertEquals(ArchiveTime(it.epochSeconds, it.nanoseconds / 100 * 100), entry.lastModified, context) }
            spec.created?.let { assertEquals(it, entry.created, context) }
            spec.lastAccessed?.let { assertEquals(it, entry.lastAccessed, context) }
            spec.mode?.let { assertEquals(it, entry.unixMode!! and 0xFFF, context) }
            assertEquals(password != null && spec.type != EntryType.DIRECTORY && expected(spec).isNotEmpty(), entry.isEncrypted, context)
        }
        reader.folderDecodes
    }

    private val chains: Map<String, List<SevenZipCoder>> = buildMap {
        put("copy", listOf(SevenZipCoder.COPY))
        put("lzma", listOf(SevenZipCoder.lzma()))
        put("lzma2", listOf(SevenZipCoder.lzma2()))
        put("ppmd", listOf(SevenZipCoder.ppmd()))
        put("bzip2", listOf(SevenZipCoder.bzip2()))
        put("deflate", listOf(SevenZipCoder.deflate()))
        put("deflate64", listOf(SevenZipCoder.deflate64()))
        put("delta4", listOf(SevenZipCoder.delta(4), SevenZipCoder.lzma2()))
        for (architecture in BranchArchitecture.entries) put("bcj-$architecture", listOf(SevenZipCoder.branch(architecture), SevenZipCoder.lzma2()))
        put("arm64-start", listOf(SevenZipCoder.branch(BranchArchitecture.ARM64, 4096), SevenZipCoder.lzma()))
        put("x86-delta", listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.delta(2), SevenZipCoder.lzma2()))
        put("three-filters", listOf(SevenZipCoder.delta(1), SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.delta(3), SevenZipCoder.ppmd()))
        put("bcj2-lzma2", listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()))
        put("bcj2-copy", listOf(SevenZipCoder.BCJ2, SevenZipCoder.COPY))
    }

    @Test
    @Feature("7z", "write")
    @Feature("7z", "write-coders")
    @Feature("7z", "write-filters")
    @Feature("7z", "write-bcj2")
    @Feature("7z", "write-header-compression")
    fun everyCoderReadsBack() {
        // Every coder solid; a few also one folder per file, with a plain header.
        val nonSolid = setOf("copy", "lzma", "lzma2", "deflate", "bcj-X86", "bcj2-lzma2", "bcj2-copy")
        for ((name, chain) in chains) for (solid in listOf(true, false)) {
            if (!solid && name !in nonSolid) continue
            val options = options { methods = chain; this.solid = solid; compressHeaders = solid }
            val bytes = SevenZipWriter.writeEntries(corpus(), write, options)
            assertReadsBack(bytes, corpus(), what = "$name solid=$solid")
        }
    }

    @Test
    @Feature("7z", "write-entries")
    fun entriesKeepTheirMetadata() {
        val bytes = SevenZipWriter.writeEntries(corpus(), write)
        reader(bytes).use { reader ->
            val byName = reader.entries().associateBy { it.name }
            // A directory and a link take their type from the mode; files get 0x20 when any entry has attributes.
            assertEquals(0x41ED, byName.getValue("top").unixMode)
            assertEquals(0x81A4, byName.getValue("top/readme.txt").unixMode)
            assertEquals(0xA1FF, byName.getValue("top/link").unixMode)
            assertEquals("readme.txt", reader.read(byName.getValue("top/link")).decodeToString())
            assertEquals(0x21, byName.getValue("top/code.exe").windowsAttributes!! and 0xFFFF)
            assertEquals(0x20, byName.getValue("top/a.txt").windowsAttributes)
            assertEquals(0x10, byName.getValue("top/empty dir").windowsAttributes)
            assertTrue(byName.getValue("top/empty dir").isDirectory)
            assertEquals(0L, byName.getValue("top/empty.bin").size)
            assertEquals(ArchiveTime(1_700_000_100, 123_456_700), byName.getValue("top/readme.txt").lastModified)
            // The first FILETIME, 1601-01-01.
            assertEquals(ArchiveTime(-11_644_473_600), byName.getValue("top/sub/ünïcødé ☃.txt").lastModified)
            assertNull(byName.getValue("top/a.txt").lastModified)
            assertEquals(CodecId.LZMA2, byName.getValue("top/a.txt").codec)
        }
    }

    // SHA-256 of archives of corpus(); any change to the bytes the writer produces shows here.
    private val goldens: Map<String, Pair<SevenZipWriteOptions, String>> by lazy {
        mapOf(
            "lzma2" to (SevenZipWriteOptions.DEFAULT to "32bca8db232c7f265dcaa35708fe42891e48f8c3e822b7518739b5ddb16e9904"),
            "copy" to (options { methods = listOf(SevenZipCoder.COPY); solid = false; compressHeaders = false } to "59ca1eb2004bf4211ae2756e6f9c5d384b389a3c982054174079c4f2aca05f40"),
            "lzma" to (options { methods = listOf(SevenZipCoder.lzma()) } to "5e31e21545aa2e1bf5dafd9cd5a23160a168613acc70a9f38543a9afe0ad1506"),
            "ppmd" to (options { methods = listOf(SevenZipCoder.ppmd()) } to "d8d3609b83116fab18c540555c0708a722ef144e0e05d56671059f331fb78329"),
            "bzip2" to (options { methods = listOf(SevenZipCoder.bzip2()) } to "6b92f75dfb011b17f735df053e12dd57708d4b431a76da9be7e1151b90644676"),
            "deflate" to (options { methods = listOf(SevenZipCoder.deflate()) } to "d7fbe8901177e16933832544368fdf793aeed2c29af660a31ef4574d97efb826"),
            "deflate64" to (options { methods = listOf(SevenZipCoder.deflate64()) } to "1f1215e9c302bf1e0c3d0aa0f0b31703f50642e1bc01b6d4183b2b4acaf69639"),
            "x86-delta" to (options { methods = chains.getValue("x86-delta") } to "2e7272d65e61c332acaa76f646b30ea3ee0128e5ed26024b6d240c6775a8a361"),
            "bcj2" to (options { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()) } to "d9241e4995cdf7778650b0163a67169159faa5a2ccc392d999ae0000a6ec0743"),
            "solid-2" to (options { solidBlockFiles = 2 } to "dabd0d2244582f56451a8c9fa3501009fb9f0d5fe38955e383c7b0001475e9da"),
            "aes" to (options { password = "secret".toCharArray(); encryptHeaders = true; keyDerivationPower = 6; crypto = FixedRandom() } to "c7b809daeb3d23748bc90fe789de9a8d995928d91b2bbd4dc948bbeb827aaa03"),
        )
    }

    @Test
    @Feature("7z", "write")
    @Feature("7z", "write-aes")
    fun goldenBytes() {
        for ((name, golden) in goldens) {
            val (options, hash) = golden
            assertEquals(hash, sha256(SevenZipWriter.writeEntries(corpus(), write, options)), name)
        }
    }

    @Test
    @Feature("7z", "write")
    fun arraySinkAndStreamWriterGiveTheSameBytes() {
        for ((name, chain) in listOf("lzma2" to chains.getValue("lzma2"), "bcj2" to chains.getValue("bcj2-lzma2"), "ppmd" to chains.getValue("ppmd"))) {
            val options = options { methods = chain; solidBlockFiles = 3 }
            val array = SevenZipWriter.writeEntries(corpus(), write, options)
            val sink = ByteArrayRandomAccessSink()
            assertEquals(array.size.toLong(), SevenZipWriter.writeEntries(corpus(), sink, write, options), name)
            assertContentEquals(array, sink.toByteArray(), name)
            val streamed = ByteArrayRandomAccessSink()
            val writer = SevenZipStreamWriter(streamed, write, options)
            for (entry in corpus()) writer.put(entry)
            assertEquals(array.size.toLong(), writer.finish(), name)
            assertContentEquals(array, streamed.toByteArray(), name)
            // The same entries give the same bytes again: nothing reads a clock.
            assertContentEquals(array, SevenZipWriter.writeEntries(corpus(), write, options), name)
        }
    }

    @Test
    @Feature("7z", "write-solid")
    fun solidBlocksSplitByCountAndSize() {
        // Eight data streams: the link's target is one, the empty file is none.
        val dataFiles = corpus().count { expected(it).isNotEmpty() }
        assertEquals(8, dataFiles)
        fun folders(options: SevenZipWriteOptions) = assertReadsBack(SevenZipWriter.writeEntries(corpus(), write, options), corpus())
        assertEquals(1, folders(SevenZipWriteOptions.DEFAULT))
        assertEquals(dataFiles, folders(options { solid = false }))
        assertEquals(4, folders(options { solidBlockFiles = 2 }))
        assertEquals(3, folders(options { solidBlockFiles = 3 }))
        // 5000 + 20000 | 70000 | 300 + 10 (the link) + 40000 + 10 + 11.
        assertEquals(3, folders(options { solidBlockSize = 41_000 }))
        assertContentEquals(
            SevenZipWriter.writeEntries(corpus(), write, options { solid = false }),
            SevenZipWriter.writeEntries(corpus(), write, options { solidBlockFiles = 1 }),
        )
        assertContentEquals(
            SevenZipWriter.writeEntries(corpus(), write, options { solid = false }),
            SevenZipWriter.writeEntries(corpus(), write, options { solidBlockSize = 1 }),
        )
        // Per-entry methods never share a folder with other methods.
        val mixed = listOf(
            EntrySpec.file("a", text(100)), EntrySpec.file("b", text(100, 1)) { method = CodecId.PPMD; options = LevelOptions(9) },
            EntrySpec.file("c", text(100, 2)) { method = CodecId.PPMD; options = LevelOptions(9) }, EntrySpec.file("d", text(100, 3)) { method = CodecId.STORE },
            EntrySpec.file("e", text(100, 4)) { method = CodecId.BZIP2 }, EntrySpec.file("f", text(100, 5)) { method = CodecId.DEFLATE },
            EntrySpec.file("g", text(100, 6)) { method = CodecId.DEFLATE64 }, EntrySpec.file("h", text(100, 7)) { method = CodecId.LZMA },
            EntrySpec.file("i", text(100, 8)),
        )
        val bytes = SevenZipWriter.writeEntries(mixed, write)
        assertEquals(8, assertReadsBack(bytes, mixed))
        reader(bytes).use { reader ->
            assertEquals(
                listOf(CodecId.LZMA2, CodecId.PPMD, CodecId.PPMD, CodecId.STORE, CodecId.BZIP2, CodecId.DEFLATE, CodecId.DEFLATE64, CodecId.LZMA, CodecId.LZMA2),
                reader.entries().map { it.codec },
            )
        }
    }

    @Test
    @Feature("7z", "write-aes")
    @Feature("7z", "write-header-encryption")
    fun encryptedArchivesNeedThePassword() {
        for (encryptHeaders in listOf(false, true)) for (chain in listOf(chains.getValue("lzma2"), chains.getValue("copy"), chains.getValue("bcj2-lzma2"))) {
            val options = options { methods = chain; password = "pässwörd".toCharArray(); this.encryptHeaders = encryptHeaders; keyDerivationPower = 4 }
            val what = "$chain headers=$encryptHeaders"
            val bytes = SevenZipWriter.writeEntries(corpus(), write, options)
            assertReadsBack(bytes, corpus(), "pässwörd", what)
            // Real random salts and IVs: two archives differ.
            assertFalse(bytes.contentEquals(SevenZipWriter.writeEntries(corpus(), write, options)), what)
            if (encryptHeaders) {
                assertFailsWith<ArchivePasswordException>(what) { reader(bytes).use { it.entries() } }
                assertFailsWith<ArchivePasswordException>(what) { reader(bytes, "wrong").use { it.entries() } }
            } else {
                reader(bytes).use { reader ->
                    assertEquals(corpus().map { it.name.trimEnd('/') }, reader.entries().map { it.name })
                    assertFailsWith<ArchivePasswordException>(what) { reader.read(reader.entries().first { it.name == "top/readme.txt" }) }
                }
                reader(bytes, "wrong").use { reader ->
                    assertFailsWith<ArchivePasswordException>(what) { reader.read(reader.entries().first { it.name == "top/readme.txt" }) }
                }
            }
        }
        // Without compression the encrypted header is still read back.
        val plainHeader = options { password = "x".toCharArray(); encryptHeaders = true; compressHeaders = false; keyDerivationPower = 0 }
        assertReadsBack(SevenZipWriter.writeEntries(corpus(), write, plainHeader), corpus(), "x")
        // The fixed random source makes encryption reproducible; the password never leaks into the bytes.
        val fixed = { options { password = "secret".toCharArray(); encryptHeaders = true; keyDerivationPower = 6; crypto = FixedRandom() } }
        val first = SevenZipWriter.writeEntries(corpus(), write, fixed())
        assertContentEquals(first, SevenZipWriter.writeEntries(corpus(), write, fixed()))
        assertFalse(first.decodeToString().contains("readme"))
    }

    @Test
    @Feature("7z", "write-entries")
    fun emptyArchivesAndEmptyEntries() {
        // 7-Zip's empty archive: the start header alone, with a next header of size 0.
        for (options in listOf(SevenZipWriteOptions.DEFAULT, options { compressHeaders = false }, options { password = "p".toCharArray(); encryptHeaders = true })) {
            val empty = SevenZipWriter.writeEntries(emptyList(), write, options)
            assertEquals(32, empty.size)
            assertContentEquals(hex("377abcaf271c0004"), empty.copyOf(8))
            reader(empty).use { assertEquals(emptyList(), it.entries()) }
        }
        val specs = listOf(EntrySpec.directory("d"), EntrySpec.directory("d/e/"), EntrySpec.file("d/z", ByteArray(0)))
        val bytes = SevenZipWriter.writeEntries(specs, write)
        assertEquals(0, assertReadsBack(bytes, specs))
        // Only the empty file is not a directory; nothing has a data stream.
        reader(bytes).use { assertEquals(listOf(true, true, false), it.entries().map { e -> e.isDirectory }) }
    }

    @Test
    @Feature("7z", "write-entries")
    fun refusesWhat7zCannotHold() {
        fun refuses(entry: EntrySpec, strict: Boolean = false) {
            val options = ArchiveWriteOptions { codecs = Codecs.REGISTRY; this.strict = strict }
            assertFailsWith<ArchiveFormatException>(entry.name) { SevenZipWriter.writeEntries(listOf(EntrySpec.file("ok", text(10)), entry), options) }
            // The stream writer refuses at put, before writing the entry.
            val writer = SevenZipStreamWriter(ByteArrayRandomAccessSink(), options)
            writer.put(EntrySpec.file("ok", text(10)))
            assertFailsWith<ArchiveFormatException>(entry.name) { writer.put(entry) }
        }
        refuses(EntrySpec.hardLink("h", "ok"))
        refuses(EntrySpec("f") { type = EntryType.FIFO })
        refuses(EntrySpec("c") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 })
        refuses(EntrySpec.file("/abs", text(1)))
        refuses(EntrySpec.file("a/../b", text(1)))
        refuses(EntrySpec.file("nul\u0000", text(1)))
        refuses(EntrySpec.file("half\uD800", text(1)))
        refuses(EntrySpec.file("dir-attribute", text(1)) { windowsAttributes = 0x10 })
        refuses(EntrySpec.file("early", text(1)) { lastModified = ArchiveTime(-11_644_473_601) })
        refuses(EntrySpec.file("late", text(1)) { lastModified = ArchiveTime(Long.MAX_VALUE / 1000) })
        refuses(EntrySpec.file("high-attributes", text(1)) { windowsAttributes = 0x10000; mode = 0x1A4 })
        // Strict refuses what 7z would drop; otherwise it is dropped.
        val dropped = listOf(
            EntrySpec.file("uid", text(1)) { uid = 1000 }, EntrySpec.file("owner", text(1)) { ownerName = "me" },
            EntrySpec.file("ctime", text(1)) { statusChanged = ArchiveTime(1) }, EntrySpec.file("xattr", text(1)) { xattrs = mapOf("user.a" to byteArrayOf(1)) },
            EntrySpec.file("comment", text(1)) { comment = "c" },
        )
        for (entry in dropped) {
            refuses(entry, strict = true)
            reader(SevenZipWriter.writeEntries(listOf(entry), write)).use { assertEquals(listOf(entry.name), it.entries().map { e -> e.name }) }
        }
        // A sparse file is stored with its holes as zeros.
        val sparse = ByteArray(10_000).also { it.fill(5, 0, 100) }
        val holes = listOf(EntrySpec("s") { data(sparse); this.holes = listOf(EntrySpec.Hole(100, 9_900)) })
        reader(SevenZipWriter.writeEntries(holes, write)).use { assertContentEquals(sparse, it.read(it.entries().single())) }
    }

    @Test
    @Feature("7z", "write")
    fun missingModulesAndBadOptionsAreNamed() {
        // Without a registry the writer has LZMA, LZMA2, Delta and the branch filters, not PPMd.
        val ppmd = assertFailsWith<ArchiveUnsupportedException> {
            SevenZipWriter.writeEntries(corpus(), sevenZip = options { methods = listOf(SevenZipCoder.ppmd()) })
        }
        assertTrue("archivekodec-ppmd" in ppmd.message!!, ppmd.message)
        assertFailsWith<ArchiveUnsupportedException> {
            SevenZipWriter.writeEntries(listOf(EntrySpec.file("z", text(10)) { method = CodecId.BZIP2 }))
        }
        assertFailsWith<ArchiveUnsupportedException> {
            SevenZipWriter.writeEntries(listOf(EntrySpec.file("z", text(10)) { method = CodecId.ZSTD }), write)
        }
        assertReadsBack(SevenZipWriter.writeEntries(corpus(), sevenZip = options { methods = chains.getValue("x86-delta") }), corpus())
        assertFailsWith<IllegalArgumentException> { options { methods = emptyList() } }
        assertFailsWith<IllegalArgumentException> { options { methods = listOf(SevenZipCoder.delta(1)) } }
        assertFailsWith<IllegalArgumentException> { options { methods = listOf(SevenZipCoder.lzma(), SevenZipCoder.delta(1)) } }
        assertFailsWith<IllegalArgumentException> { options { methods = listOf(SevenZipCoder.lzma(), SevenZipCoder.lzma2()) } }
        assertFailsWith<IllegalArgumentException> { options { methods = listOf(SevenZipCoder.delta(1), SevenZipCoder.BCJ2, SevenZipCoder.lzma()) } }
        assertFailsWith<IllegalArgumentException> { options { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.delta(1), SevenZipCoder.lzma()) } }
        assertFailsWith<IllegalArgumentException> { options { methods = List(4) { SevenZipCoder.delta(1) } + SevenZipCoder.lzma() } }
        assertFailsWith<IllegalArgumentException> { options { encryptHeaders = true } }
        assertFailsWith<IllegalArgumentException> { options { password = CharArray(0) } }
        assertFailsWith<IllegalArgumentException> { options { keyDerivationPower = 25 } }
        assertFailsWith<IllegalArgumentException> { options { solidBlockFiles = 0 } }
        assertFailsWith<IllegalArgumentException> { options { solidBlockSize = 0 } }
        assertFailsWith<IllegalArgumentException> { SevenZipCoder.delta(0) }
        assertFailsWith<IllegalArgumentException> { SevenZipCoder.delta(257) }
        assertFailsWith<IllegalArgumentException> { SevenZipCoder.branch(BranchArchitecture.X86, 16) }
        assertFailsWith<IllegalArgumentException> { SevenZipCoder.branch(BranchArchitecture.ARM64, 2) }
        // Options a coder does not take are refused before anything is written.
        assertFailsWith<IllegalArgumentException> {
            SevenZipStreamWriter(ByteArrayRandomAccessSink(), write, options { methods = listOf(SevenZipCoder.lzma(PpmdOptions { level = 3 })) })
        }
        // The options keep a copy of the password.
        val password = "abc".toCharArray()
        val options = options { this.password = password }
        password.fill('x')
        assertEquals("abc", options.password!!.concatToString())
    }

    @Test
    @Feature("7z", "write")
    fun dataMustMatchItsSize() {
        val short = EntrySpec("short") { data(ByteSource.of(text(10)), 20) }
        assertFailsWith<ArchiveFormatException> { SevenZipWriter.writeEntries(listOf(short), write) }
        val long = EntrySpec("long") { data(ByteSource.of(text(30)), 20) }
        assertFailsWith<ArchiveFormatException> { SevenZipWriter.writeEntries(listOf(long), write) }
        // A file of size 0 has no stream, and its source must be empty too.
        val empty = EntrySpec("empty") { data(ByteSource.of(text(3)), 0) }
        assertFailsWith<ArchiveFormatException> { SevenZipWriter.writeEntries(listOf(empty), write) }
        assertFailsWith<ArchiveFormatException> { SevenZipStreamWriter(ByteArrayRandomAccessSink(), write).put(EntrySpec("empty") { data(ByteSource.of(text(3)), 0) }) }
        SevenZipWriter.writeEntries(listOf(EntrySpec("empty") { data(ByteSource.of(ByteArray(0)), 0) }), write)
        // A BCJ2 folder is buffered; it checks the same.
        assertFailsWith<ArchiveFormatException> {
            SevenZipWriter.writeEntries(listOf(EntrySpec("long") { data(ByteSource.of(text(30)), 20) }), write, options { methods = chains.getValue("bcj2-lzma2") })
        }
    }

    @Test
    @Feature("7z", "write")
    fun streamWriterIsFailStop() {
        val sink = ByteArrayRandomAccessSink()
        val writer = SevenZipStreamWriter(sink, write)
        writer.put(EntrySpec.file("a", text(100)))
        assertFailsWith<ArchiveFormatException> { writer.put(EntrySpec("b") { data(ByteSource.of(text(5)), 50) }) }
        assertFailsWith<IllegalStateException> { writer.put(EntrySpec.file("c", text(1))) }
        assertFailsWith<IllegalStateException> { writer.finish() }
        // A finished writer takes nothing more, and finish is not repeated.
        val done = SevenZipStreamWriter(ByteArrayRandomAccessSink(), write)
        done.put(EntrySpec.file("a", text(100)))
        val size = done.finish()
        assertTrue(size > 32)
        assertFailsWith<IllegalStateException> { done.put(EntrySpec.file("c", text(1))) }
    }

    @Test
    @Feature("7z", "write-coders")
    fun largeInputsCrossTheCodersBuffers() {
        // Past LZMA's held input, LZMA2's per-block dictionary resets, PPMd's held input and
        // bzip2's 900 kB block, at small settings so the test stays quick.
        val big = ByteArray(1_500_000) { (it / 1000 + it % 7).toByte() } + Random(5).nextBytes(300_000) + text(400_000)
        fun specs() = listOf(EntrySpec.file("big", big), EntrySpec("big-streamed") { data(ByteSource.of(big), big.size.toLong()) }, EntrySpec.file("tail", text(100)))
        val small = LzmaOptions { level = 0 }
        for (chain in listOf(listOf(SevenZipCoder.lzma(small)), listOf(SevenZipCoder.lzma2(small)), listOf(SevenZipCoder.ppmd(PpmdOptions { level = 1 })), listOf(SevenZipCoder.bzip2()))) {
            reader(SevenZipWriter.writeEntries(specs(), write, options { methods = chain })).use { reader ->
                val entries = reader.entries()
                assertContentEquals(big, reader.read(entries[0]), chain.toString())
                assertContentEquals(big, reader.read(entries[1]), chain.toString())
                assertContentEquals(text(100), reader.read(entries[2]), chain.toString())
            }
        }
    }

    @Test
    @Feature("7z", "write")
    @Feature("7z", "write-solid")
    fun randomEntriesRoundTrip() {
        val random = Random(7)
        val all = chains.values.toList()
        repeat(40) { round ->
            val specs = ArrayList<EntrySpec>()
            val names = HashSet<String>()
            repeat(random.nextInt(0, 12)) {
                var name = "r" + random.nextInt(1000) + if (random.nextBoolean()) "/x${random.nextInt(50)}" else ""
                while (!names.add(name)) name += "_"
                val size = listOf(0, 1, 2, 15, 100, 4096, 70_000)[random.nextInt(7)]
                val data = if (random.nextBoolean()) random.nextBytes(size) else text(size, random.nextInt(100))
                specs += when (random.nextInt(6)) {
                    0 -> EntrySpec.directory(name) { if (random.nextBoolean()) mode = random.nextInt(0x200) }
                    1 -> EntrySpec.symbolicLink(name, "t" + random.nextInt(100))
                    2 -> { streamed[name] = data; EntrySpec(name) { data(ByteSource.of(data), size.toLong()) } }
                    else -> EntrySpec.file(name, data) {
                        if (random.nextBoolean()) lastModified = ArchiveTime(random.nextLong(-11_644_473_600, 10_000_000_000), random.nextInt(1_000_000_000))
                        if (random.nextBoolean()) mode = random.nextInt(0x1000)
                        if (random.nextInt(4) == 0) method = listOf(CodecId.STORE, CodecId.LZMA, CodecId.LZMA2, CodecId.PPMD, CodecId.BZIP2, CodecId.DEFLATE)[random.nextInt(6)]
                    }
                }
            }
            val options = options {
                methods = all[random.nextInt(all.size)]
                solid = random.nextInt(4) != 0
                solidBlockFiles = random.nextInt(1, 6)
                solidBlockSize = random.nextLong(1, 200_000)
                compressHeaders = random.nextBoolean()
                if (random.nextInt(4) == 0) { password = "pw$round".toCharArray(); encryptHeaders = random.nextBoolean(); keyDerivationPower = 0 }
            }
            val bytes = SevenZipWriter.writeEntries(specs, write, options)
            val streamedSpecs = specs.map { if (it.isStreamed) EntrySpec(it.name) { data(ByteSource.of(streamed.getValue(it.name)), it.size) } else it }
            assertReadsBack(bytes, specs, options.password?.concatToString(), "round $round ${options.methods}")
            if (options.password == null) assertContentEquals(bytes, SevenZipWriter.writeEntries(streamedSpecs, write, options), "round $round")
        }
    }
}
