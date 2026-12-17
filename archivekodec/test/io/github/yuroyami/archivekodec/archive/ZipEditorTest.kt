package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.zip.ZipEditor
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** ZIP in place (design/stage-6-symmetry.md, plan step 12): ZipEditor's append and delete. */
class ZipEditorTest {
    private val text = "Appending keeps every member where it was.\n".repeat(300).encodeToByteArray()
    private val noise = ByteArray(5000) { (it * 7919 + (it shr 3)).toByte() }

    private fun spec(name: String, data: ByteArray, method: CodecId? = null): EntrySpec = EntrySpec.file(name, data) {
        this.method = method
        lastModified = ArchiveTime(1_700_000_000)
        mode = 0x1A4
    }

    private fun entries(): List<EntrySpec> = listOf(
        spec("a.txt", text),
        EntrySpec.directory("dir") { lastModified = ArchiveTime(1_700_000_000) },
        spec("dir/noise.bin", noise, CodecId.STORE),
        spec("b.txt", text.copyOf(1000)),
        EntrySpec.symbolicLink("dir/link", "../a.txt"),
        spec("empty", ByteArray(0)),
    )

    /** What ZipStreamWriter writes for [entries] in one go, with [comment] if any. */
    private fun streamed(entries: List<EntrySpec>, comment: String? = null): ByteArray {
        val out = ByteArrayBuilder(1 shl 16)
        val options = ArchiveWriteOptions { this.comment = comment }
        ZipStreamWriter(ByteSink { b, o, l -> out.append(b, o, l) }, options).apply { entries.forEach { put(it) }; finish() }
        return out.takeByteArray()
    }

    private fun contents(archive: ByteArray, password: String? = null): List<Pair<String, ByteArray>> {
        val options = ArchiveOpenOptions { if (password != null) this.password = ArchivePasswordProvider.of(password) }
        return ZipReader(ByteArrayRandomAccessSource(archive), options).use { reader ->
            reader.entries().map { it.name to if (it.isDirectory) ByteArray(0) else reader.read(it) }
        }
    }

    private fun assertSameContents(want: List<Pair<String, ByteArray>>, got: List<Pair<String, ByteArray>>) {
        assertEquals(want.map { it.first }, got.map { it.first })
        for ((w, g) in want.zip(got)) assertContentEquals(w.second, g.second, w.first)
    }

    /** The central directory's start, from the classic end record. */
    private fun directoryStart(archive: ByteArray): Int {
        var at = archive.size - 22
        while (readU32Le(archive, at) != 0x06054b50L) at--
        return readU32Le(archive, at + 16).toInt()
    }

    @Test
    @Feature("zip", "append")
    fun appendingGivesTheBytesOfWritingEverythingAtOnce() {
        val all = entries()
        val first = streamed(entries().take(3), comment = "kept")
        val appended = ZipEditor.append(first, entries().drop(3))
        assertContentEquals(streamed(all, comment = "kept"), appended)
        // The members already there are untouched, byte for byte.
        val start = directoryStart(first)
        assertContentEquals(first.copyOf(start), appended.copyOf(start))
        assertSameContents(contents(streamed(all)), contents(appended))
    }

    @Test
    @Feature("zip", "append")
    fun appendStreamsSourcesAndKeepsEncryptedMembersVerbatim() {
        val aes = ZipWriter.write(listOf(ZipWriter.FileSpec("secret.txt", text), ZipWriter.FileSpec("noise.bin", noise, ZipMethod.STORED)), "old comment", ZipEncryption("pw".toCharArray()))
        val crypto = ZipWriter.write(listOf(ZipWriter.FileSpec("zc.txt", text)), ZipEncryption.insecureZipCrypto("pw".toCharArray()))
        for (archive in listOf(aes, crypto)) {
            val streamedData = EntrySpec("streamed.bin") { data(ByteSource.of(noise), noise.size.toLong()) }
            val appended = ZipEditor.append(archive, listOf(streamedData, spec("plain.txt", text)))
            val start = directoryStart(archive)
            assertContentEquals(archive.copyOf(start), appended.copyOf(start))
            val got = contents(appended, password = "pw")
            assertSameContents(contents(archive, password = "pw") + listOf("streamed.bin" to noise, "plain.txt" to text), got)
            val comment = if (archive === aes) "old comment" else ""
            assertEquals(comment, appended.copyOfRange(appended.size - comment.length, appended.size).decodeToString())
        }
    }

    @Test
    @Feature("zip", "append")
    fun anArchiveCommentInTheOptionsReplacesTheOldOne() {
        val first = streamed(entries().take(2), comment = "old")
        val appended = ZipEditor.append(first, entries().drop(2).take(1), ArchiveWriteOptions { comment = "new" })
        assertContentEquals(streamed(entries().take(3), comment = "new"), appended)
    }

    @Test
    @Feature("zip", "append")
    fun aFailedAppendLeavesTheArchiveAsItWas() {
        val first = streamed(entries(), comment = "c")
        val sink = ByteArrayRandomAccessSink().apply { write(0, first) }
        var served = 0
        val failing = EntrySpec("late.bin") {
            data(ByteSource { into, offset, length ->
                if (served > 70_000) throw ArchiveIOException("the source failed", IllegalStateException("test"))
                val n = minOf(length, 4096)
                into.fill(1, offset, offset + n)
                served += n
                n
            }, 1_000_000)
        }
        assertFailsWith<ArchiveIOException> { ZipEditor.append(ByteArrayRandomAccessSource(first), sink, listOf(spec("new.txt", text), failing)) }
        assertContentEquals(first, sink.toByteArray())
        // Names already there and repeated names are refused before anything is written.
        assertFailsWith<ArchiveFormatException> { ZipEditor.append(first, listOf(spec("a.txt", text))) }
        assertFailsWith<ArchiveFormatException> { ZipEditor.append(first, listOf(EntrySpec.directory("dir"))) }
        assertFailsWith<ArchiveFormatException> { ZipEditor.append(first, listOf(spec("x", text), spec("x", text))) }
    }

    @Test
    @Feature("zip", "delete")
    fun deletingWithoutCompactionRewritesOnlyTheDirectory() {
        val archive = streamed(entries(), comment = "c")
        val deleted = ZipEditor.delete(archive, listOf("dir/noise.bin", "b.txt"))
        val start = directoryStart(archive)
        assertEquals(start, directoryStart(deleted))
        assertContentEquals(archive.copyOf(start), deleted.copyOf(start))
        assertSameContents(contents(archive).filter { it.first != "dir/noise.bin" && it.first != "b.txt" }, contents(deleted))
        assertTrue(deleted.size < archive.size)
        assertEquals("c", deleted.copyOfRange(deleted.size - 1, deleted.size).decodeToString())
        assertFailsWith<IllegalArgumentException> { ZipEditor.delete(archive, listOf("missing")) }
    }

    @Test
    @Feature("zip", "delete")
    fun compactionGivesTheBytesOfWritingTheRestAtOnce() {
        val all = entries()
        val archive = streamed(all, comment = "c")
        for (remove in listOf(setOf("a.txt"), setOf("b.txt"), setOf("empty"), setOf("dir/noise.bin", "dir/link"), all.map { it.name.let { n -> if (n == "dir") "dir/" else n } }.toSet())) {
            val compacted = ZipEditor.delete(archive, remove, compact = true)
            val kept = entries().filter { (if (it.type == EntryType.DIRECTORY) "${it.name}/" else it.name) !in remove }
            assertContentEquals(streamed(kept, comment = "c"), compacted, "removing $remove")
        }
        // A later compaction drops what a delete without one left behind, after the first member.
        val left = ZipEditor.delete(archive, listOf("dir/noise.bin", "b.txt"))
        val sink = ByteArrayRandomAccessSink().apply { write(0, left) }
        assertEquals(0, ZipEditor.delete(ByteArrayRandomAccessSource(left), sink, true, ArchiveOpenOptions.DEFAULT) { false })
        assertContentEquals(streamed(entries().filter { it.name != "dir/noise.bin" && it.name != "b.txt" }, comment = "c"), sink.toByteArray())
    }

    @Test
    @Feature("zip", "delete")
    fun compactionKeepsDescriptorsAndEncryptedMembers() {
        val aes = ZipWriter.write(listOf(ZipWriter.FileSpec("one", text), ZipWriter.FileSpec("two", noise), ZipWriter.FileSpec("three", text)), ZipEncryption("pw".toCharArray()))
        val compacted = ZipEditor.delete(aes, listOf("two"), compact = true)
        assertSameContents(contents(aes, "pw").filter { it.first != "two" }, contents(compacted, "pw"))
        val two = ZipReader(ByteArrayRandomAccessSource(aes)).use { reader -> reader.entries().single { it.name == "two" } }
        assertTrue(aes.size - compacted.size > two.compressedSize)
        // Info-ZIP style descriptors with and without the signature, on an archive with a prefix.
        val prefix = ByteArray(100) { 0x4D }
        val zip = prefix + streamed(entries())
        val result = ZipEditor.delete(zip, listOf("a.txt"), compact = true)
        assertContentEquals(prefix, result.copyOf(100))
        assertSameContents(contents(zip).drop(1), contents(result))
        assertContentEquals(prefix + streamed(entries().drop(1)), result)
        val appended = ZipEditor.append(result, listOf(spec("a.txt", text)))
        assertSameContents(contents(result) + ("a.txt" to text), contents(appended))
    }

    @Test
    fun splitAndSpannedArchivesAreRefused() {
        val archive = streamed(entries().take(2))
        val spanned = byteArrayOf(0x50, 0x4B, 7, 8) + archive
        assertFailsWith<ArchiveUnsupportedException> { ZipEditor.append(spanned, listOf(spec("x", text))) }
        // The end record names disk 1 of a split archive.
        val split = archive.copyOf().also { it[it.size - 22 + 4] = 1; it[it.size - 22 + 6] = 1 }
        assertFailsWith<ArchiveUnsupportedException> { ZipEditor.delete(split, listOf("a.txt")) }
    }

    @Test
    fun aSourceThatMissedAnEarlierEditIsRefused() {
        val archive = streamed(entries().take(2))
        val stale = ByteArrayRandomAccessSource(archive)
        val sink = ByteArrayRandomAccessSink().apply { write(0, archive) }
        ZipEditor.append(stale, sink, listOf(spec("new.txt", text)))
        val appended = sink.toByteArray()
        // The old source still shows the archive before the append; editing from it would drop new.txt.
        assertFailsWith<IllegalArgumentException> { ZipEditor.delete(stale, sink, listOf("a.txt"), compact = true) }
        assertContentEquals(appended, sink.toByteArray())
        assertEquals(1, ZipEditor.delete(ByteArrayRandomAccessSource(appended), sink, listOf("a.txt"), compact = true))
        assertEquals(listOf("dir/", "new.txt"), contents(sink.toByteArray()).map { it.first })
    }

    @Test
    fun aSinkThatCannotShrinkIsRefusedAndTheArchiveRestored() {
        val archive = streamed(entries())
        val backing = ByteArrayRandomAccessSink().apply { write(0, archive) }
        val sink = object : RandomAccessSink {
            override val size: Long get() = backing.size
            override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) = backing.write(offset, bytes, from, length)
        }
        assertFailsWith<ArchiveUnsupportedException> { ZipEditor.delete(ByteArrayRandomAccessSource(archive), sink, listOf("a.txt")) }
        assertContentEquals(archive, backing.toByteArray())
        backing.truncate(10)
        assertEquals(10, backing.size)
        backing.write(12, byteArrayOf(5))
        assertContentEquals(archive.copyOf(10) + byteArrayOf(0, 0, 5), backing.toByteArray())
    }

    @Test
    @Feature("zip", "append")
    @Feature("zip", "delete")
    fun editsCrossTheZip64Boundary() {
        // A stored member at 0, a hole of zeros, and the directory just below 4 GiB.
        val first = streamed(listOf(spec("a.txt", text, CodecId.STORE)))
        val start = directoryStart(first)
        val base = 0xFFFFFF00L
        val sink = SparseSink()
        sink.write(0, first, 0, start)
        val directory = first.copyOfRange(start, first.size)
        sink.write(base, directory)
        // The end record's directory offset moves to where the directory now is.
        sink.write(base + directory.size - 22 + 16, byteArrayOf(0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        assertEquals(listOf("a.txt"), ZipReader(sink.source()).entries().map { it.name })

        // b's header starts below 4 GiB, its data ends past it, and c's header lies past it.
        ZipEditor.append(sink.source(), sink, listOf(spec("b.bin", noise, CodecId.STORE), spec("c.txt", text)))
        val end = sink.size
        assertEquals(0x06054b50L, readU32Le(sink.read(end - 22, 22), 0))
        assertEquals(0x07064b50L, readU32Le(sink.read(end - 42, 4), 0), "a ZIP64 locator")
        ZipReader(sink.source()).use { reader ->
            val listed = reader.entries()
            assertEquals(listOf("a.txt", "b.bin", "c.txt"), listed.map { it.name })
            assertEquals(base, listed[1].localHeaderOffset())
            assertTrue(listed[2].localHeaderOffset() > 0xFFFFFFFFL)
            assertContentEquals(noise, reader.read(listed[1]))
            assertContentEquals(text, reader.read(listed[2]))
        }

        // Deleting a with compaction moves b and c down; c's offset stays in its ZIP64 field.
        ZipEditor.delete(sink.source(), sink, listOf("a.txt"), compact = true)
        ZipReader(sink.source()).use { reader ->
            val listed = reader.entries()
            assertEquals(listOf("b.bin", "c.txt"), listed.map { it.name })
            assertEquals(0L, listed[0].localHeaderOffset())
            assertTrue(listed[1].localHeaderOffset() < 10_000)
            assertContentEquals(noise, reader.read(listed[0]))
            assertContentEquals(text, reader.read(listed[1]))
        }
        assertTrue(sink.size < 20_000, "the archive shrank to ${sink.size}")
    }

    /** A listed ZIP entry's local header offset, which the reader keeps as its data offset. */
    private fun ArchiveEntry.localHeaderOffset(): Long = dataOffset

    /** A sink of 64 KiB pages that keeps only the pages written with something other than zeros. */
    private class SparseSink : RandomAccessSink {
        private val pages = HashMap<Long, ByteArray>()
        override var size: Long = 0
            private set

        override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
            var done = 0
            while (done < length) {
                val at = offset + done
                val index = at ushr 16
                val inPage = (at and 0xFFFF).toInt()
                val n = minOf(length - done, PAGE - inPage)
                val page = pages[index]
                if (page != null || (from + done until from + done + n).any { bytes[it] != 0.toByte() }) {
                    bytes.copyInto(page ?: ByteArray(PAGE).also { pages[index] = it }, inPage, from + done, from + done + n)
                }
                done += n
            }
            if (offset + length > size) size = offset + length
        }

        override fun truncate(size: Long) {
            if (size >= this.size) return
            pages.keys.filter { it shl 16 >= size }.forEach { pages.remove(it) }
            pages[size ushr 16]?.fill(0, (size and 0xFFFF).toInt())
            this.size = size
        }

        fun read(offset: Long, length: Int): ByteArray = ByteArray(length).also { into ->
            for (i in 0 until length) {
                val at = offset + i
                into[i] = pages[at ushr 16]?.get((at and 0xFFFF).toInt()) ?: 0
            }
        }

        fun source(): RandomAccessSource = object : RandomAccessSource {
            override val size: Long get() = this@SparseSink.size
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                if (offset >= size) return -1
                val n = minOf(length.toLong(), size - offset).toInt()
                var done = 0
                while (done < n) {
                    val at = offset + done
                    val inPage = (at and 0xFFFF).toInt()
                    val m = minOf(n - done, PAGE - inPage)
                    val page = pages[at ushr 16]
                    if (page == null) into.fill(0, intoOffset + done, intoOffset + done + m) else page.copyInto(into, intoOffset + done, inPage, inPage + m)
                    done += m
                }
                return n
            }
        }

        private companion object {
            const val PAGE = 1 shl 16
        }
    }
}
