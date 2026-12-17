package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Codecs
import kotlin.random.Random

/**
 * One HFS+ volume of every kind of file [HfsImageWriter] writes: text, noise in twelve extents
 * (four in the extents overflow file), an empty file, a resource fork, extended attributes, a
 * symbolic link, two hard links, and `decmpfs` files of zlib, LZVN and LZFSE, inline and in
 * resource forks. [expected] holds what each reads as.
 */
internal object HfsSample {
    fun words(n: Int): ByteArray =
        buildString { var i = 0; while (length < n) { append("word ").append(i * 7919 % 1000).append(if (i % 13 == 12) "\n" else " "); i++ } }.substring(0, n).encodeToByteArray()

    val hello = "hello, hfs\n".encodeToByteArray()
    private val big = words(200_000)
    private val noise = Random(7).nextBytes(70_000)
    private val linked = words(5000)

    /** The files of [volume]: name to data. */
    val expected: Map<String, ByteArray> = mapOf(
        "hello.txt" to hello,
        "dir/words.txt" to words(100_000),
        "dir/noise.bin" to noise,
        "dir/empty" to ByteArray(0),
        "dir/sub/with rsrc" to "data fork".encodeToByteArray(),
        "dir/sub/with rsrc:rsrc" to "resource fork bytes".encodeToByteArray(),
        "dir/sub/attrs" to "x".encodeToByteArray(),
        "link" to "dir/words.txt".encodeToByteArray(),
        "hard-a" to linked,
        "dir/hard-b" to linked,
        "zlib-inline" to big.copyOf(3000),
        "zlib-stored" to big.copyOf(100),
        "zlib-rsrc" to big,
        "lzvn-inline" to big.copyOf(500),
        "lzvn-rsrc" to big,
        "lzfse-inline" to big.copyOf(400),
        "lzfse-rsrc" to big,
    )

    fun volume(hfsx: Boolean = false, wrapper: Boolean = false, blockSize: Int = 4096): ByteArray {
        val w = HfsImageWriter(blockSize = blockSize, hfsx = hfsx, wrapper = wrapper)
        w.file("hello.txt", hello)
        w.folder("dir")
        w.file("dir/words.txt", words(100_000))
        w.file("dir/noise.bin", noise, fragments = 12)
        w.file("dir/empty", ByteArray(0))
        w.folder("dir/sub")
        w.file("dir/sub/with rsrc", "data fork".encodeToByteArray(), resource = "resource fork bytes".encodeToByteArray())
        w.file("dir/sub/attrs", "x".encodeToByteArray(), xattrs = mapOf("user.note" to "a note".encodeToByteArray(), "com.apple.FinderInfo" to ByteArray(32) { it.toByte() }))
        w.symlink("link", "dir/words.txt")
        w.hardLinks(linked, "hard-a", "dir/hard-b")
        w.compressed("zlib-inline", AppleTestCodecs.decmpfs(3, 3000, Codecs.ZLIB.compress(big.copyOf(3000))), null)
        w.compressed("zlib-stored", AppleTestCodecs.decmpfs(3, 100, byteArrayOf(0xFF.toByte()) + big.copyOf(100)), null)
        val zlibBlocks = big.toList().chunked(65536).map { Codecs.ZLIB.compress(it.toByteArray()) }
        w.compressed("zlib-rsrc", AppleTestCodecs.decmpfs(4, big.size.toLong()), AppleTestCodecs.zlibResourceFork(zlibBlocks))
        w.compressed("lzvn-inline", AppleTestCodecs.decmpfs(7, 500, AppleTestCodecs.lzvnLiterals(big.copyOf(500))), null)
        // Full 64 KiB blocks are stored (0x06 and the bytes), as an encoder stores a block that does not shrink.
        val lzvnBlocks = big.toList().chunked(65536).map { if (it.size == 65536) byteArrayOf(6) + it.toByteArray() else AppleTestCodecs.lzvnLiterals(it.toByteArray()) }
        w.compressed("lzvn-rsrc", AppleTestCodecs.decmpfs(8, big.size.toLong()), AppleTestCodecs.offsetTableFork(lzvnBlocks))
        w.compressed("lzfse-inline", AppleTestCodecs.decmpfs(11, 400, AppleTestCodecs.lzfseRaw(big.copyOf(400))), null)
        val lzfseBlocks = big.toList().chunked(65536).map { AppleTestCodecs.lzfseRaw(it.toByteArray()) }
        w.compressed("lzfse-rsrc", AppleTestCodecs.decmpfs(12, big.size.toLong()), AppleTestCodecs.offsetTableFork(lzfseBlocks))
        return w.build()
    }
}
