package io.github.yuroyami.archivekodec.archive.api

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

/** archivekodec-archive-api needs only base: it names no reader and no codec. */
class ArchiveApiAloneTest {
    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
        )) {
            try {
                Class.forName(name, false, javaClass.classLoader)
                fail("$name is reachable from archivekodec-archive-api")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun registriesComposeWithoutReaders() {
        val source = ByteArrayRandomAccessSource("MAGIC and more".encodeToByteArray())
        assertNull(FormatRegistry.EMPTY.detect(source))
        val spec = FormatSpec.recognized(ArchiveFormat.BROTLI) { header, _ -> header.size >= 5 && header.decodeToString(0, 5) == "MAGIC" }
        assertSame(spec, FormatRegistry.of(spec).detect(source))
        assertNull(ArchiveOpenOptions.DEFAULT.codecs)
    }
}
