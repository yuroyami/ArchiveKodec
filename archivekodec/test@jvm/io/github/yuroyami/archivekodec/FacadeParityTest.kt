package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.archive.zipFile
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveErrorKind
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Kotlin and Java side of facades.toml: every `jvm` member it names exists and is public, its
 * kinds are exactly [ArchiveErrorKind], and the same fixtures fail with the same kinds as the
 * JavaScript checks in integration-tests/js-consumer and JsExportsTest.
 */
class FacadeParityTest {
    private val table = File(repositoryRoot(), "facades.toml").readLines()
    private val hello = "hello".encodeToByteArray()

    @Test
    fun everyJvmMemberExists() {
        val members = table.mapNotNull { MEMBER.matchEntire(it.trim())?.groupValues?.get(1) }.filter { it.isNotEmpty() }
        assertTrue(members.size >= 15, "facades.toml lists only ${members.size} JVM members")
        val missing = members.filterNot { reference ->
            val (owner, name) = reference.split('#')
            val type = runCatching { Class.forName(owner) }.getOrNull() ?: return@filterNot false
            type.methods.any { it.name == name && Modifier.isPublic(it.modifiers) }
        }
        assertTrue(missing.isEmpty(), "facades.toml names JVM members that do not exist: $missing")
    }

    @Test
    fun theKindsAreTheEnum() {
        val start = table.indexOfFirst { it.trim() == "[kinds]" }
        assertTrue(start >= 0, "facades.toml has no [kinds] table")
        val listed = table.drop(start + 1).takeWhile { !it.trim().startsWith("[") }
            .mapNotNull { KIND.matchEntire(it.trim())?.groupValues?.get(1) }
        assertEquals(ArchiveErrorKind.entries.map { it.name.lowercase() }, listed)
    }

    @Test
    fun theSameFixturesFailWithTheSameKinds() {
        fun kindOf(block: () -> Unit): ArchiveErrorKind = assertFailsWith<ArchiveException> { block() }.kind
        val small = ArchiveLimits.DEFAULT.copy { maxUncompressedBytes = 100 }
        assertEquals(ArchiveErrorKind.LIMIT, kindOf { Codecs.GZIP.decompress(Codecs.GZIP.compress(ByteArray(5000)), small) })
        assertEquals(ArchiveErrorKind.FORMAT, kindOf { ArchiveKodec.open(ByteArray(64) { 0x50 }) { format = io.github.yuroyami.archivekodec.archive.ArchiveFormat.ZIP }.entries() })
        assertEquals(ArchiveErrorKind.FORMAT, kindOf { Codecs.GZIP.decompress(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0)) })
        val locked = ZipWriter.write(listOf(zipFile("a.txt", hello)), ZipEncryption("secret".toCharArray(), 256))
        assertEquals(ArchiveErrorKind.PASSWORD, kindOf { ArchiveKodec.open(locked).let { it.read(it.entries().single()) } })
        val reader = ArchiveKodec.open(ZipWriter.write(listOf(zipFile("a.txt", hello))))
        val entry = reader.entries().single()
        reader.close()
        assertEquals(ArchiveErrorKind.CLOSED, kindOf { reader.read(entry) })
        assertFailsWith<IllegalArgumentException> { ArchiveLimits.DEFAULT.copy { maxUncompressedBytes = -1 } }
    }

    @Test
    fun javaSeesKindAsAGetter() {
        val getter = ArchiveException::class.java.getMethod("getKind")
        assertEquals(ArchiveErrorKind::class.java, getter.returnType)
        assertEquals(ArchiveErrorKind.OTHER, getter.invoke(ArchiveException("custom")))
    }

    private fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "facades.toml").isFile) return dir
            dir = dir.parentFile
        }
        fail("cannot find facades.toml from ${System.getProperty("user.dir")}")
    }

    private companion object {
        val MEMBER = Regex("""^jvm\s*=\s*"([^"]*)"$""")
        val KIND = Regex("""^(\w+)\s*=\s*".*"$""")
    }
}
