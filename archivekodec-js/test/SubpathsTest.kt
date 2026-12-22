package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.js.subpath.brotli.compress as brotli
import io.github.yuroyami.archivekodec.js.subpath.brotli.decompress as unbrotli
import io.github.yuroyami.archivekodec.js.subpath.bzip2.compress as bzip2
import io.github.yuroyami.archivekodec.js.subpath.bzip2.decompress as bunzip2
import io.github.yuroyami.archivekodec.js.subpath.gzip.compress as gzipped
import io.github.yuroyami.archivekodec.js.subpath.gzip.decompress as gunzipped
import io.github.yuroyami.archivekodec.js.subpath.lz4.compress as lz4ed
import io.github.yuroyami.archivekodec.js.subpath.lz4.decompress as unlz4ed
import io.github.yuroyami.archivekodec.js.subpath.snappy.compress as snappy
import io.github.yuroyami.archivekodec.js.subpath.snappy.decompress as unsnappy
import io.github.yuroyami.archivekodec.js.subpath.xz.compress as xz
import io.github.yuroyami.archivekodec.js.subpath.xz.decompress as unxz
import io.github.yuroyami.archivekodec.js.subpath.zstd.compress as zstd
import io.github.yuroyami.archivekodec.js.subpath.zstd.decompress as unzstd
import io.github.yuroyami.archivekodec.js.subpath.sevenzip.open as open7z
import io.github.yuroyami.archivekodec.js.subpath.sevenzip.write as write7z
import io.github.yuroyami.archivekodec.js.subpath.tar.open as openTar
import io.github.yuroyami.archivekodec.js.subpath.tar.write as writeTar
import io.github.yuroyami.archivekodec.js.subpath.zip.open as openZip
import io.github.yuroyami.archivekodec.js.subpath.zip.write as writeZip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import org.khronos.webgl.Uint8Array

/** The npm subpaths: each round-trips, matches the root module, and fails with the same kinds. */
class SubpathsTest {
    private val data = "subpath ".repeat(300).encodeToByteArray().toUint8()

    @Test
    fun codecsRoundTrip() {
        assertBytes(data, gunzipped(gzipped(data, 9)))
        assertBytes(gzip(data, 9), gzipped(data, 9))
        assertBytes(data, unzstd(zstd(data)))
        assertBytes(data, unbrotli(brotli(data)))
        assertBytes(data, bunzip2(bzip2(data)))
        assertBytes(data, unxz(xz(data)))
        assertBytes(data, unlz4ed(lz4ed(data)))
        assertBytes(data, unsnappy(snappy(data)))
        assertBytes(data, decompress("zstd", zstd(data)))
    }

    @Test
    fun archivesRoundTrip() {
        val members = arrayOf(ZipMember("a.txt", data), ZipMember("dir/b.bin", byteArrayOf(1, 2, 3).toUint8()))
        for ((format, archive) in listOf("zip" to openZip(writeZip(members)), "tar" to openTar(writeTar(members)), "7z" to open7z(write7z(members)))) {
            assertEquals(listOf("a.txt", "dir/b.bin"), archive.entries.map { it.name }, format)
            assertBytes(data, archive.read("a.txt"), format)
            archive.close()
        }
        val locked = writeZip(members, "pw")
        assertBytes(data, openZip(locked, "pw").read("a.txt"))
        assertBytes(data, open(locked, password = "pw").read("a.txt"))
    }

    @Test
    fun failuresCarryTheirKind() {
        fun kindOf(block: () -> Unit): Any? = assertFails(block).asDynamic().kind
        assertEquals("limit", kindOf { unzstd(zstd(Uint8Array(5000)), 100.0) })
        assertEquals("format", kindOf { openZip(Uint8Array(64)) })
        assertEquals("password", kindOf { openZip(writeZip(arrayOf(ZipMember("a", data)), "pw")).read("a") })
    }
}
