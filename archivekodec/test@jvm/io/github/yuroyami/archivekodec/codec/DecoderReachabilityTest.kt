package io.github.yuroyami.archivekodec.codec

import java.io.DataInputStream
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The decoding half of every built-in codec must not name an encoder class, so a shrinker can
 * drop the encoders of a consumer that only decodes. This checks each class's own constant pool;
 * the size probes measure what a shrinker keeps in the end.
 */
class DecoderReachabilityTest {
    private val decoders = listOf(
        "codec/deflate/Deflate", "codec/deflate/Deflate64", "codec/bzip2/Bzip2", "codec/lzma/Lzma", "codec/lzma/Lzma2",
        "codec/lzma/Xz", "codec/zstd/Zstd", "codec/brotli/Brotli", "codec/ppmd/Ppmd", "wrapper/Gzip", "wrapper/Zlib",
        "codec/lz4/Lz4", "codec/snappy/Snappy", "codec/snappy/SnappyFramed", "codec/lzw/Lzw", "codec/packbits/PackBits",
        "codec/palmdoc/Palmdoc", "codec/lzma/Lzip", "codec/lzw/Compress", "codec/lzo/Lzop",
    ).map { "io/github/yuroyami/archivekodec/${it}Decoding" }

    private val encoderNames = Regex("(Encoder|Encoding|EncoderSession|EncoderMatchTable)(\\$|$)|/deflate/Deflate$")

    @Test fun decodersNameNoEncoder() {
        for (name in decoders) {
            val referenced = classReferences(name)
            val encoders = referenced.filter { encoderNames.containsMatchIn(it) }
            assertTrue(encoders.isEmpty(), "$name references $encoders")
        }
    }

    /** The class names in the constant pool of [name]. */
    private fun classReferences(name: String): Set<String> {
        val stream = javaClass.classLoader.getResourceAsStream("$name.class") ?: error("no class $name")
        DataInputStream(stream.buffered()).use { input ->
            input.readInt(); input.readUnsignedShort(); input.readUnsignedShort()
            val count = input.readUnsignedShort()
            val utf8 = HashMap<Int, String>()
            val classes = ArrayList<Int>()
            var i = 1
            while (i < count) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> utf8[i] = input.readUTF()
                    7 -> classes.add(input.readUnsignedShort())
                    8, 16, 19, 20 -> input.readUnsignedShort()
                    15 -> { input.readUnsignedByte(); input.readUnsignedShort() }
                    3, 4, 9, 10, 11, 12, 17, 18 -> input.readInt()
                    5, 6 -> { input.readLong(); i++ }
                    else -> error("constant pool tag $tag in $name")
                }
                i++
            }
            return classes.mapNotNull { utf8[it] }.toSet()
        }
    }
}
