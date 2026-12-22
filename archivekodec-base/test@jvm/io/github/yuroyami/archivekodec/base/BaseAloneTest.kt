package io.github.yuroyami.archivekodec.base

import kotlin.random.Random
import io.github.yuroyami.archivekodec.util.intHash64
import io.github.yuroyami.archivekodec.util.longHash64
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

    @Test
    fun bothFormsOfTheHashAgree() {
        val random = Random(336)
        val data = random.nextBytes(64)
        repeat(2_000) {
            val offset = random.nextInt(data.size - 8)
            val shift = random.nextInt(32)
            val high = random.nextInt()
            val low = random.nextInt()
            val bits = 1 + random.nextInt(32)
            assertEquals(longHash64(data, offset, shift, high, low, bits), intHash64(data, offset, shift, high, low, bits))
        }
    }
}
