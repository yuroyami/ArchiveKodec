package io.github.yuroyami.archivekodec.base

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Store
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.PathGuard
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/** archivekodec-base works with nothing beside it, and names no codec or format module. */
class BaseAloneTest {
    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
        )) {
            try {
                Class.forName(name, false, javaClass.classLoader)
                fail("$name is reachable from archivekodec-base")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsOwnPartsWork() {
        val crc = Crc32()
        crc.update("123456789".encodeToByteArray())
        assertEquals(0xCBF43926L, crc.value())
        val data = "stored".encodeToByteArray()
        assertContentEquals(data, Store.decompress(Store.compress(data), ArchiveLimits.DEFAULT))
        assertNull(CodecRegistry.EMPTY.decoder(Store.id))
        assertEquals("a/b", PathGuard.sanitize("./a//b"))
    }
}
