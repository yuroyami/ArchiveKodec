package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Third-party RAR archives (testResources@jvm/rar, see its README): RAR 1.5 and 2.0
 * compression, volume sets in both naming schemes with members split across volumes, and
 * RAR 3.x and RAR5 encryption of file data and of headers. Every member reads, whole and
 * streamed, with the size and CRC-32 that 7-Zip or unar extract (expected.tsv).
 */
class RarFixturesTest {
    private val dir = javaClass.classLoader.getResource("rar/README.md")!!.let { File(it.toURI()).parentFile }
    private val limits = ArchiveLimits { rejectUnsafeNames = false }

    /** The files next to [first] as RAR names volumes, as `SiblingVolumes` in archivekodec-io does; [hide] pretends some are missing. */
    private class RarVolumes(private val first: File, private val hide: Set<Int> = emptySet()) : VolumeResolver {
        override fun volume(index: Int): RandomAccessSource? =
            file(index)?.takeIf { it.isFile && index !in hide }?.let { ByteArrayRandomAccessSource(it.readBytes()) }

        override fun name(index: Int): String = file(index)?.name ?: "volume $index"

        private fun file(index: Int): File? {
            if (index == 0) return first
            val part = Regex("""(.*\.part)(\d+)\.rar""").matchEntire(first.name)
            if (part != null) {
                val digits = part.groupValues[2]
                return File(first.parentFile, part.groupValues[1] + (digits.toInt() + index).toString().padStart(digits.length, '0') + ".rar")
            }
            return File(first.parentFile, first.name.removeSuffix(".rar") + ".r" + (index - 1).toString().padStart(2, '0'))
        }
    }

    private fun open(file: File, password: String? = null, hide: Set<Int> = emptySet()) = RarReader(
        ByteArrayRandomAccessSource(file.readBytes()),
        ArchiveOpenOptions {
            limits = this@RarFixturesTest.limits
            volumes = RarVolumes(file, hide)
            if (password != null) this.password = ArchivePasswordProvider.of(password)
        },
    )

    private fun fixture(name: String) = File(dir, name)

    @Feature("rar", "old-methods")
    @Feature("rar", "encryption")
    @Feature("rar", "multi-volume")
    @Feature("rar", "rar29")
    @Feature("rar", "rar5")
    @Test
    fun everyMemberReadsAsTheReferenceToolsExtractIt() {
        val expected = linkedMapOf<Pair<String, String>, MutableMap<String, String>>()
        for (line in File(dir, "expected.tsv").readLines()) {
            if (line.startsWith("#") || line.isBlank()) continue
            val (archive, password, member, size, crc) = line.split('\t')
            expected.getOrPut(archive to password) { sortedMapOf() }[member] = if (size == "wrong-password") size else "$size $crc"
        }
        for ((key, members) in expected) {
            val (archive, password) = key
            val actual = sortedMapOf<String, String>()
            open(fixture(archive), password.takeIf { it != "-" }).use { reader ->
                for (entry in reader.entries()) {
                    if (entry.isDirectory) continue
                    if (members[entry.name] == "wrong-password") {
                        assertFailsWith<ArchivePasswordException>("$archive: ${entry.name}") { reader.read(entry, limits) }
                        actual[entry.name] = "wrong-password"
                        continue
                    }
                    val whole = reader.read(entry, limits)
                    val out = ByteArrayOutputStream()
                    assertEquals(whole.size.toLong(), reader.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }, limits))
                    assertContentEquals(whole, out.toByteArray(), "$archive: ${entry.name} streamed")
                    actual[entry.name] = "${whole.size} ${"%08x".format(Crc32.of(whole))}"
                }
            }
            assertEquals(members, actual, archive)
        }
    }

    /** RAR 1.5, RAR 2.0, a RAR 2.0 volume set and an encrypted RAR 3.x volume set of the same three files. */
    @Feature("rar", "old-methods")
    @Feature("rar", "multi-volume")
    @Feature("rar", "encryption")
    @Test
    fun theSameFilesInEveryVersion() {
        fun files(name: String, password: String? = null) = open(fixture("sharpcompress/$name"), password).use { r ->
            r.entries().filter { !it.isDirectory }.associate { it.name.lowercase().replace("tect", "тест") to r.read(it, limits) }
        }
        val reference = files("Rar2.rar")
        assertEquals(setOf("exe/test.exe", "jpg/test.jpg", "тест.txt"), reference.keys)
        for ((name, password) in listOf("Rar15.rar" to null, "Rar2.multi.rar" to null, "Rar.EncryptedParts.part01.rar" to "test")) {
            val files = files(name, password)
            assertEquals(reference.keys, files.keys, name)
            for ((path, bytes) in reference) assertContentEquals(bytes, files.getValue(path), "$name: $path")
        }
    }

    @Feature("rar", "multi-volume")
    @Test
    fun volumesThatCannotBeFollowed() {
        // Without a resolver, a member that continues in the next volume is refused when read.
        RarReader(ByteArrayRandomAccessSource(fixture("sharpcompress/Rar2.multi.rar").readBytes()), limits).use {
            val error = assertFailsWith<ArchiveUnsupportedException> { it.read(it.entries().first { e -> !e.isDirectory }, limits) }
            assertTrue("VolumeResolver" in error.message!!, error.message)
        }
        // A missing volume is named; the members before it still read.
        open(fixture("sharpcompress/Rar2.multi.rar"), hide = setOf(3)).use {
            val files = it.entries().filter { e -> !e.isDirectory }
            var failures = 0
            for (entry in files) {
                try {
                    it.read(entry, limits)
                } catch (error: ArchiveUnsupportedException) {
                    assertTrue("Rar2.multi.r02" in error.message!!, error.message)
                    failures++
                }
            }
            assertTrue(failures in 1 until files.size, "$failures of ${files.size}")
        }
        // Opened on a later volume, a member that began in an earlier one is refused.
        open(fixture("libarchive/rar5_multiarchive_solid.part02.rar")).use {
            val first = it.entries().first { e -> !e.isDirectory }
            val error = assertFailsWith<ArchiveUnsupportedException> { it.read(first, limits) }
            assertTrue("earlier volume" in error.message!!, error.message)
        }
    }

    @Feature("rar", "encryption")
    @Test
    fun passwordsAreAskedForAndChecked() {
        // Encrypted headers: nothing lists without the password, or with a wrong one.
        for (name in listOf("rarfile/rar5-hpsw.rar", "rarfile/rar3-comment-hpsw.rar", "libarchive/rar_encryption_header.rar", "sharpcompress/Rar.EncryptedParts.part01.rar")) {
            assertFailsWith<ArchivePasswordException>(name) { open(fixture(name)).use { it.entries() } }
            assertFailsWith<ArchivePasswordException>(name) { open(fixture(name), "not the password").use { it.entries() } }
        }
        // Encrypted data: the listing is there; reading needs the password.
        for (name in listOf("rarfile/rar5-psw.rar", "libarchive/rar4_encrypted.rar", "libarchive/rar_encryption_data.rar")) {
            open(fixture(name)).use {
                val entry = it.entries().first { e -> e.isEncrypted && e.size > 0 }
                assertFailsWith<ArchivePasswordException>(name) { it.read(entry, limits) }
            }
            open(fixture(name), "not the password").use {
                assertFailsWith<ArchivePasswordException>(name) { it.read(it.entries().first { e -> e.isEncrypted && e.size > 0 }, limits) }
            }
        }
        // The password provider is asked once per member it is needed for, with the member's name.
        val asked = mutableListOf<String?>()
        RarReader(
            ByteArrayRandomAccessSource(fixture("libarchive/rar5_encrypted.rar").readBytes()),
            ArchiveOpenOptions { password = ArchivePasswordProvider { name -> asked += name; "password".toCharArray() } },
        ).use {
            val entry = it.entries().first { e -> e.isEncrypted }
            assertEquals(18, it.read(entry, limits).size)
            assertTrue(asked == listOf<String?>(entry.name), "$asked")
        }
    }

    @Feature("rar", "rar5")
    @Feature("rar", "encryption")
    @Test
    fun aDamagedBlake2spHashIsCaught() {
        val bytes = fixture("rarfile/rar5-psw-blake.rar").readBytes()
        val name = open(fixture("rarfile/rar5-psw-blake.rar"), "password").use { r -> r.entries().first { !it.isDirectory }.name }
        // Flip a byte of the first file header's BLAKE2sp hash, and give the header its CRC-32 again.
        assertTrue(damageFirstHash(bytes), "the fixture has a hash record")
        RarReader(ByteArrayRandomAccessSource(bytes), ArchiveOpenOptions { limits = this@RarFixturesTest.limits; password = ArchivePasswordProvider.of("password") }).use { r ->
            val entry = r.entries().single { it.name == name }
            val error = assertFailsWith<ArchiveFormatException> { r.read(entry, limits) }
            assertTrue("BLAKE2sp" in (error.message ?: ""), "${error.message}")
        }
    }

    /** Walk the RAR5 blocks to the first file header with a hash record, flip its first hash byte and fix the header CRC-32. */
    private fun damageFirstHash(rar: ByteArray): Boolean {
        var pos = 8
        while (pos + 7 <= rar.size) {
            var at = pos + 4
            fun vint(): Long {
                var value = 0L
                var shift = 0
                while (true) {
                    val b = rar[at++].toInt() and 0xFF
                    value = value or ((b and 0x7F).toLong() shl shift)
                    if (b < 0x80) return value
                    shift += 7
                }
            }
            val size = vint().toInt()
            val start = at
            val end = start + size
            val type = vint().toInt()
            val flags = vint().toInt()
            val extra = if (flags and 1 != 0) vint().toInt() else 0
            val data = if (flags and 2 != 0) vint() else 0L
            if (type == 2 && extra > 0) {
                at = end - extra
                while (at < end) {
                    val recordSize = vint().toInt()
                    val recordEnd = at + recordSize
                    if (vint() == 2L && vint() == 0L) {
                        rar[at] = (rar[at].toInt() xor 1).toByte()
                        val crc = Crc32().apply { update(rar, pos + 4, end - pos - 4) }.value()
                        for (i in 0 until 4) rar[pos + i] = (crc ushr (8 * i)).toByte()
                        return true
                    }
                    at = recordEnd
                }
            }
            pos = end + data.toInt()
        }
        return false
    }
}
