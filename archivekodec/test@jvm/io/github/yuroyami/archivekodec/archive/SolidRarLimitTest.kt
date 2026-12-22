package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class SolidRarLimitTest {
    @Test
    fun theLastMemberIsNotChargedForTheOnesBeforeIt() {
        val dir = File(javaClass.classLoader.getResource("rar/README.md")!!.toURI()).parentFile
        val files = dir.walk().filter { it.name in setOf("rar4_solid_encrypted.rar", "rar5_solid_encrypted.rar") }.toList()
        assertEquals(2, files.size)
        for (file in files) {
            val options = ArchiveOpenOptions { password = ArchivePasswordProvider.of("password") }
            ArchiveKodec.open(ByteArrayRandomAccessSource(file.readBytes()), options).use { reader ->
                val members = reader.entries().filter { !it.isDirectory }
                val limits = ArchiveLimits { maxUncompressedBytes = members.maxOf { it.size } }
                assertEquals(members.last().size, reader.read(members.last(), limits).size.toLong(), file.name)
            }
        }
    }
}
