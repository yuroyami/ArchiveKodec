package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.archive.zipFile
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.deflate.InflateError
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.readU32Le
import io.github.yuroyami.archivekodec.wrapper.Zlib
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

class ArchiveErrorContractTest {
    @Test
    fun invalidArchiveMagicUsesTheSharedFormatContract() {
        for (operation in listOf<() -> Unit>(
            { ArReader(ByteArrayRandomAccessSource(byteArrayOf())).entries() },
            { ZipReader(ByteArrayRandomAccessSource(byteArrayOf())).entries() },
            { ArchiveKodec.open(ByteArrayRandomAccessSource(byteArrayOf())) },
        )) {
            val error = assertFailsWith<ArchiveFormatException> { operation() }
            assertEquals(0L, error.offset)
        }
    }

    @Test
    fun unsupportedFormatsHaveASeparateTypedCategory() {
        assertFailsWith<ArchiveUnsupportedException> {
            // A zlib stream is recognized, but open removes no zlib layer and no reader opens it.
            ArchiveKodec.open(ByteArrayRandomAccessSource(io.github.yuroyami.archivekodec.Codecs.ZLIB.compress(ByteArray(14))))
        }
    }

    @Test
    fun invalidGnuNameOffsetsCannotEscapeAsNumberOrSliceErrors() {
        for (name in listOf("/12abc", "/2147483648", "/10")) {
            val error = assertFailsWith<ArchiveFormatException> {
                ArReader(ByteArrayRandomAccessSource(ar(name))).entries()
            }
            assertEquals(8L, error.offset)
            assertEquals(name, error.entryName)
        }
    }

    @Test
    fun corruptDeflatePreservesItsCauseAndRebasesTheOffsetToTheArchive() {
        val bytes = ZipWriter.write(listOf(zipFile("bad", byteArrayOf(65), ZipMethod.DEFLATED)))
        val payload = 33
        bytes[payload] = 7 // final block with reserved BTYPE=3
        val reader = ZipReader(ByteArrayRandomAccessSource(bytes))
        val error = assertFailsWith<ArchiveFormatException> { reader.read(reader.entries().single()) }
        assertEquals("bad", error.entryName)
        assertEquals((payload + 1).toLong(), error.offset)
        assertEquals(InflateError.INVALID_BLOCK_TYPE, assertIs<InflateException>(error.cause).error)
        assertTrue(error.toString().contains("bad"))
    }

    @Test
    fun unsupportedZipMethodsAndBudgetFailuresRetainEntryContext() {
        val bytes = ZipWriter.write(listOf(zipFile("a", byteArrayOf(65), ZipMethod.STORED)))
        bytes[8] = 11 // A reserved method, consistently unsupported in both headers.
        bytes[readU32Le(bytes, bytes.size - 6).toInt() + 10] = 11
        val reader = ZipReader(ByteArrayRandomAccessSource(bytes))
        val error = assertFailsWith<ArchiveUnsupportedException> { reader.read(reader.entries().single()) }
        assertEquals("a", error.entryName)
        assertEquals(8L, error.offset)
        assertTrue(error.message!!.contains("method 11"))
        val valid = ZipReader(ByteArrayRandomAccessSource(ZipWriter.write(listOf(zipFile("b", byteArrayOf(65), ZipMethod.STORED)))))
        val bomb = assertFailsWith<DecompressionBombException> {
            valid.read(valid.entries().single(), ArchiveLimits { maxUncompressedBytes = 0 })
        }
        assertEquals("b", bomb.entryName)
        assertIs<DecompressionBombException>(bomb.cause)
    }

    @Test
    fun requiredZlibDictionariesUseTheUnsupportedCategory() {
        // CPython zlib.compressobj(zdict=b"hello dictionary") over b"hello".
        val input = "78bb3529066bcb00f101062c0215".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val error = assertFailsWith<ArchiveUnsupportedException> { Zlib.decompress(input) }
        assertEquals(2L, error.offset)
        assertTrue(error.message!!.contains("3529066b"))
        for (size in 2..5) assertFailsWith<ArchiveFormatException> { Zlib.decompress(input.copyOf(size)) }
    }

    @Test
    fun readerDescriptionsDoNotTriggerParsing() {
        val reader = ZipReader(ByteArrayRandomAccessSource(byteArrayOf()))
        assertEquals("ZipReader(source=ByteArrayRandomAccessSource(size=0))", reader.toString())
    }

    private fun ar(name: String): ByteArray {
        val header = ByteArray(60) { 32 }
        name.encodeToByteArray().copyInto(header)
        header[48] = 48; header[58] = 0x60; header[59] = 10
        return "!<arch>\n".encodeToByteArray() + header
    }
}
