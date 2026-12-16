package io.github.yuroyami.archivekodec.sizeprobes

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.wrapper.Zlib

// The four size probes of design/stage-1-measurement.md (M4). Each app module under size-probes/
// calls one of them from its main, so each build keeps only what that probe reaches. Each returns
// a number that main prints, so no compiler can drop the work. See size-probes/README.md.

/** `ArchiveKodec.VERSION` only: the floor every consumer pays. */
fun emptyProbe(): Int = ArchiveKodec.VERSION.length

/** One zlib stream: what an image decoder (PNG) pays. */
fun zlibProbe(): Int = Zlib.decompress(hex(ZLIB)).size

/** A ZIP with one stored and one DEFLATE entry, read through `ZipReader`. */
fun zipProbe(): Int = ZipReader(ByteArrayRandomAccessSource(hex(ZIP))).use { reader ->
    reader.entries().sumOf { reader.read(it).size }
}

/** `ArchiveKodec.open` and one round trip through every codec: everything the library has. */
fun fullProbe(): Int {
    var total = ArchiveKodec.open(hex(ZIP)).use { reader -> reader.entries().sumOf { reader.read(it).size } }
    val input = hex(ZLIB)
    for (id in Codecs.REGISTRY.implemented.distinct()) {
        if (id == CodecId.STORE) continue
        val encoder = Codecs.REGISTRY.encoder(id) ?: continue
        val decoder = Codecs.REGISTRY.decoder(id) ?: continue
        total += decoder.decompress(encoder.compress(input)).size
    }
    return total
}

// Hex rather than Base64, so no probe pulls in the standard library's codec.
private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

private const val ZLIB =
    "789cabcac94c522828ca4f4ad551a8c2cae60200e4d00c5e"

private const val ZIP =
    "504b03041400000000000000215cea59066c0d0000000d0000000a00000073746f7265642e74787473746f7265642062" +
    "797465730a504b03041400000008000000215c1d7e464b160000002f0000000c0000006465666c617465642e7478744b" +
    "494dcb492c494d5148aa2c492dd65148c1cbe70200504b010214031400000000000000215cea59066c0d0000000d0000" +
    "000a000000000000000000000080010000000073746f7265642e747874504b010214031400000008000000215c1d7e46" +
    "4b160000002f0000000c00000000000000000000008001350000006465666c617465642e747874504b05060000000002" +
    "00020072000000750000000000"
