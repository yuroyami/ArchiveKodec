package io.github.yuroyami.archivekodec.sizeprobes

import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipReader

// The basic-ZIP profile of design/stage-3-module-split.md (D6): the zip probe's archive, read by
// a consumer of archivekodec-zip alone, with the ZIP reader's own methods (STORE, DEFLATE and
// Deflate64). See size-probes/README.md.

/** A ZIP with one stored and one DEFLATE entry, read through `ZipReader` from archivekodec-zip. */
fun basicZipProbe(): Int = ZipReader(ByteArrayRandomAccessSource(hex(ZIP))).use { reader ->
    reader.entries().sumOf { reader.read(it).size }
}

// Hex rather than Base64, so the probe pulls in no codec of the standard library.
private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

// The same archive as the zip probe's.
private const val ZIP =
    "504b03041400000000000000215cea59066c0d0000000d0000000a00000073746f7265642e74787473746f7265642062" +
    "797465730a504b03041400000008000000215c1d7e464b160000002f0000000c0000006465666c617465642e7478744b" +
    "494dcb492c494d5148aa2c492dd65148c1cbe70200504b010214031400000000000000215cea59066c0d0000000d0000" +
    "000a000000000000000000000080010000000073746f7265642e747874504b010214031400000008000000215c1d7e46" +
    "4b160000002f0000000c00000000000000000000008001350000006465666c617465642e747874504b05060000000002" +
    "00020072000000750000000000"
