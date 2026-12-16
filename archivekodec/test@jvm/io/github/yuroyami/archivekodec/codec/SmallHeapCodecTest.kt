package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.fail

/**
 * Stage 2's acceptance check for codecs (design/stage-2-bounded-memory.md), run with
 * ARCHIVEKODEC_SMALL_HEAP=1 (ARCHIVEKODEC_SMALL_HEAP_ONLY=id,id for some): every codec of
 * Codecs.REGISTRY encodes [SIZE] bytes through its EncoderSession into a file, then decodes
 * that file from a ByteSource into a sink, each in a child JVM whose heap is a third of the data.
 * Both must finish and agree on the CRC-32. Codecs in [KNOWN] are gaps with their reason: they
 * must still fail, so a fix removes the mark.
 */
class SmallHeapCodecTest {
    @Test
    fun everyCodecStreamsMoreDataThanTheHeap() {
        // Minutes of work, so opt-in: CI's small-heap job sets it.
        if (System.getenv("ARCHIVEKODEC_SMALL_HEAP") != "1") return
        val only = System.getenv("ARCHIVEKODEC_SMALL_HEAP_ONLY")?.split(',')?.toSet()
        val failures = mutableListOf<String>()
        val scratch = File.createTempFile("archivekodec-small-heap", ".bin")
        try {
            for (id in Codecs.REGISTRY.implemented.distinct().map { it.name }.sorted()) {
                if (id == "store" || (only != null && id !in only)) continue
                // Encoding and decoding are judged apart: when the encoder does not stream, a child
                // with a large heap writes the input, so the decoder is still measured.
                val encoded = runCatching { child("encode", id, scratch, HEAP_MIB) }
                if (encoded.isFailure) child("encode", id, scratch, 2048)
                val expected = encoded.getOrElse { child("crc", id, scratch, 64) }
                val decoded = runCatching { child("decode", id, scratch, HEAP_MIB).also { check(it == expected) { "decoded CRC $it, expected $expected" } } }
                judge("$id.encode", encoded, failures)
                judge("$id.decode", decoded, failures)
            }
        } finally {
            scratch.delete()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private fun judge(name: String, result: Result<String>, failures: MutableList<String>) {
        val known = KNOWN[name]
        when {
            result.isSuccess && known != null -> failures += "$name: streams now; remove its known gap ($known)"
            result.isFailure && known == null -> failures += "$name: ${result.exceptionOrNull()?.message}"
            result.isFailure -> println("Known gap, $name: $known")
            else -> println("$name streams ${SIZE shr 20} MiB in a $HEAP_MIB MiB heap")
        }
    }

    private fun child(mode: String, id: String, file: File, heapMib: Int): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xmx${heapMib}m", "-cp", System.getProperty("java.class.path"),
            SmallHeapCodecMain::class.java.name, mode, id, file.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("Picked up") }
        val status = process.waitFor()
        check(status == 0) { "$mode exited with $status: ${output.take(2).joinToString(" | ")}" }
        return output.last()
    }

    companion object {
        const val SIZE: Long = 128L shl 20
        const val HEAP_MIB = 40
        // Raw Snappy can never be bounded: the length comes first and a copy may reach the start of the output. The rest are Stage 2's work list.
        val KNOWN: Map<String, String> = mapOf(
            "brotli.decode" to "buffers the whole input",
            "brotli.encode" to "buffers the whole input",
            "compress.encode" to "buffers the whole input",
            "deflate64.decode" to "buffers the whole input",
            "deflate64.encode" to "buffers the whole input",
            "lzma.encode" to "buffers the whole input",
            "lzma2.decode" to "buffers the whole input",
            "lzma2.encode" to "buffers the whole input",
            "lzop.encode" to "buffers the whole input",
            "lzw.decode" to "buffers the whole input",
            "lzw.encode" to "buffers the whole input",
            "packbits.decode" to "buffers the whole input",
            "packbits.encode" to "buffers the whole input",
            "palmdoc.decode" to "buffers the whole input",
            "palmdoc.encode" to "buffers the whole input",
            "ppmd.decode" to "buffers the whole input",
            "ppmd.encode" to "buffers the whole input",
            "snappy-framed.decode" to "buffers the whole input",
            "snappy-framed.encode" to "buffers the whole input",
            "snappy.decode" to "the length comes first and a copy may reach the start of the output",
            "snappy.encode" to "the length comes first and a copy may reach the start of the output",
        )
    }
}

/** Runs in the child JVM: encode generated data to the file, or decode the file, and print the CRC-32. */
object SmallHeapCodecMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, id, path) = args
        val crc = CRC32()
        if (mode == "crc") {
            generate { chunk, n -> crc.update(chunk, 0, n) }
        } else if (mode == "encode") {
            val encoder = checkNotNull(Codecs.REGISTRY.encoder(CodecId(id)))
            FileOutputStream(path).buffered(1 shl 16).use { out ->
                val session = encoder.encoder(ByteSink { bytes, offset, length -> out.write(bytes, offset, length) })
                generate { chunk, n ->
                    crc.update(chunk, 0, n)
                    session.write(chunk, 0, n)
                }
                session.finish()
            }
        } else {
            val decoder = checkNotNull(Codecs.REGISTRY.decoder(CodecId(id)))
            val limits = ArchiveLimits { maxCompressionRatio = Int.MAX_VALUE }
            FileInputStream(path).buffered(1 shl 16).use { input ->
                val source = ByteSource { into, offset, length -> input.read(into, offset, length) }
                decoder.decompress(source, ByteSink { bytes, offset, length -> crc.update(bytes, offset, length) }, limits)
            }
        }
        println(crc.value.toString(16))
    }

    /** [SmallHeapCodecTest.SIZE] bytes of words from a small vocabulary, compressible about 3:1, in 64 KiB chunks. */
    private fun generate(each: (ByteArray, Int) -> Unit) {
        val chunk = ByteArray(1 shl 16)
        var state = 0x2545F491
        var left = SmallHeapCodecTest.SIZE
        val words = "the of and to in archive stream window block match literal entry header ".split(' ')
        var word = ""
        var at = 0
        while (left > 0) {
            val n = minOf(chunk.size.toLong(), left).toInt()
            for (i in 0 until n) {
                if (at >= word.length) {
                    state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                    word = words[(state ushr 1) % words.size] + if (state and 7 == 0) "\n" else " "
                    at = 0
                }
                chunk[i] = word[at++].code.toByte()
            }
            each(chunk, n)
            left -= n
        }
    }
}
