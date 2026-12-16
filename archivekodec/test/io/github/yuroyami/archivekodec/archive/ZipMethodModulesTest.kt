package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A ZIP reader given only its own methods names the module that decodes a missing one, and
 * reads the member once that module's registration is added (design/stage-3-module-split.md, D3, D4).
 */
class ZipMethodModulesTest {
    private val data = "composed from modules ".repeat(500).encodeToByteArray()

    private class Case(val method: Int, val codec: Codec, val registrar: String, val register: (CodecRegistry) -> CodecRegistry)

    private val cases = listOf(
        Case(12, Codecs.BZIP2, "Bzip2Codecs", Bzip2Codecs::register),
        Case(14, Codecs.LZMA, "LzmaCodecs", LzmaCodecs::register),
        Case(93, Codecs.ZSTD, "ZstdCodecs", ZstdCodecs::register),
        Case(95, Codecs.XZ, "LzmaCodecs", LzmaCodecs::register),
        Case(98, Codecs.PPMD, "PpmdCodecs", PpmdCodecs::register),
    )

    @Test
    fun aMissingMethodNamesItsModuleAndTheRegistryToPass() {
        for (case in cases) {
            val zip = oneMemberZip(case.method, case.codec.compress(data), data)
            val error = ZipReader(ByteArrayRandomAccessSource(zip), ZipReader.METHODS).use { reader ->
                assertFailsWith<ArchiveUnsupportedException>("${case.method}") { reader.read(reader.entries().single()) }
            }
            val message = error.message!!
            val artifact = MethodModules.artifact(case.codec.id)!!
            for (part in listOf("ZIP method ${case.method}", artifact, "${case.registrar}.register", "io.github.yuroyami:archivekodec,")) {
                assertTrue(part in message, "${case.method}: '$part' not in: $message")
            }
            // The sequential reader says the same.
            val streamed = assertFailsWith<ArchiveUnsupportedException>("${case.method} streamed") {
                val reader = ZipStreamReader(ByteSource.of(zip), codecs = ZipReader.METHODS)
                reader.next()!!
                reader.read({ _, _, _ -> })
            }
            assertTrue(artifact in streamed.message!!, streamed.message)
        }
    }

    @Test
    fun aMethodNoModuleImplementsIsNotSupported() {
        val error = ZipReader(ByteArrayRandomAccessSource(oneMemberZip(97, data, data)), Codecs.REGISTRY).use { reader ->
            assertFailsWith<ArchiveUnsupportedException> { reader.read(reader.entries().single()) }
        }
        assertEquals("ZIP method 97 not supported", error.message!!.substringBefore(" ("))
    }

    @Test
    fun aModuleRegistrationAddedToTheReadersMethodsReadsTheMember() {
        for (case in cases.filter { it.method != 14 && it.method != 98 }) {
            val zip = oneMemberZip(case.method, case.codec.compress(data), data)
            ZipReader(ByteArrayRandomAccessSource(zip), case.register(ZipReader.METHODS)).use { reader ->
                assertEquals(data.decodeToString(), reader.read(reader.entries().single()).decodeToString(), "${case.method}")
            }
        }
    }
}

/** A ZIP of one member, `member.txt`, holding [data] stored as [compressed] with ZIP [method]. */
internal fun oneMemberZip(method: Int, compressed: ByteArray, data: ByteArray): ByteArray {
    val out = ByteArrayBuilder(compressed.size + 200)
    fun u16(v: Int) { out.append(v.toByte()); out.append((v ushr 8).toByte()) }
    fun u32(v: Long) { u16(v.toInt() and 0xFFFF); u16((v ushr 16).toInt() and 0xFFFF) }
    val name = "member.txt".encodeToByteArray()
    val crc = Crc32.of(data)
    fun common() {
        u16(63); u16(0); u16(method); u16(0); u16(0x21); u32(crc)
        u32(compressed.size.toLong()); u32(data.size.toLong()); u16(name.size); u16(0)
    }
    u32(0x04034b50); common(); out.append(name); out.append(compressed)
    val directory = out.size.toLong()
    u32(0x02014b50); u16(63); common(); u16(0); u16(0); u16(0); u32(0); u32(0); out.append(name)
    val directorySize = out.size - directory
    u32(0x06054b50); u16(0); u16(0); u16(1); u16(1); u32(directorySize); u32(directory); u16(0)
    return out.takeByteArray()
}
