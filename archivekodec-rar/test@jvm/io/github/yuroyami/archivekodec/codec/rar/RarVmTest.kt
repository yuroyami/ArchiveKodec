package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class RarVmTest {
    /** The core module holds the fixture; tests run from this module's folder or the project's. */
    private val fixture = listOf("..", ".").map { File(it, "archivekodec/testResources@jvm/rar4/filter.rar") }.first { it.exists() }

    @Test
    fun theVirtualMachineRunsRarsOwnFilterBytecode() {
        // The x86 filter normally runs natively once its bytecode is recognized; run that bytecode
        // in the machine instead, and the CRC-32 still has to match.
        RarFilter.interpretStandardFilters = true
        try {
            val reader = RarReader(ByteArrayRandomAccessSource(fixture.readBytes()))
            try {
                assertEquals(listOf(204288), reader.entries().filter { !it.isDirectory }.map { reader.read(it).size })
            } finally {
                reader.close()
            }
        } finally {
            RarFilter.interpretStandardFilters = false
        }
    }
}
