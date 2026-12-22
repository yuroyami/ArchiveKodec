package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.ar.ArStreamReader
import io.github.yuroyami.archivekodec.archive.ar.ArWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A damaged member header is an error, not the end of the archive. */
class ArDamagedHeaderTest {
    private val archive = ArWriter.write(listOf(EntrySpec.file("a", byteArrayOf(1, 2)), EntrySpec.file("b", byteArrayOf(3, 4))))

    private fun streamed(bytes: ByteArray): Int {
        val reader = ArStreamReader(ByteSource.of(bytes))
        return generateSequence { reader.next() }.count()
    }

    @Test
    fun aDamagedOrCutHeaderFails() {
        val damaged = archive.copyOf().also { it[128] = 0 }
        for (bytes in listOf(damaged, archive.copyOf(100), archive + "junk".encodeToByteArray())) {
            assertFailsWith<ArchiveFormatException> { ArReader(ByteArrayRandomAccessSource(bytes)).entries() }
            assertFailsWith<ArchiveFormatException> { streamed(bytes) }
        }
        assertEquals(70L, assertFailsWith<ArchiveFormatException> { ArReader(ByteArrayRandomAccessSource(damaged)).entries() }.offset)
    }

    @Test
    fun paddingAfterTheLastMemberIsAccepted() {
        for (padding in listOf(ByteArray(3), ByteArray(70_000), byteArrayOf(10))) {
            assertEquals(2, ArReader(ByteArrayRandomAccessSource(archive + padding)).entries().size)
            assertEquals(2, streamed(archive + padding))
        }
    }
}
