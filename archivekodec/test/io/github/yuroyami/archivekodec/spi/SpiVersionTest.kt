package io.github.yuroyami.archivekodec.spi

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SpiVersionTest {
    @Test
    fun aMatchingVersionPassesTheValueThrough() {
        val registry = CodecRegistry.EMPTY
        assertSame(registry, SpiVersion.checked("archivekodec-x", SpiVersion.CURRENT, registry))
        assertTrue(FlateCodecs.register(CodecRegistry.EMPTY).implemented.isNotEmpty())
    }

    @Test
    fun anotherVersionFailsNamingBoth() {
        val error = assertFailsWith<IllegalStateException> { SpiVersion.check("archivekodec-x", SpiVersion.CURRENT + 1) }
        assertEquals(
            "archivekodec-x was built for ArchiveKodec SPI version ${SpiVersion.CURRENT + 1}, but archivekodec-base provides " +
                "version ${SpiVersion.CURRENT}. Use the same ArchiveKodec version for every module, for example through the archivekodec-bom platform.",
            error.message,
        )
    }
}
