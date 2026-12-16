package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * A sink for one decoded folder of a solid archive that routes each file's range of the
 * folder to that file's sink: range `i` covers `[offsets[i], offsets[i] + sizes[i])`, the
 * ranges in order and apart. [open] gives range `i`'s sink, or null to drop it, when the folder
 * output reaches it; [close] hears its CRC-32 once it is whole. Bytes outside every range are
 * dropped, so a reader decodes the folder once whatever it keeps.
 */
@InternalArchiveKodecApi
public class RangeSplitter(
    private val offsets: LongArray,
    private val sizes: LongArray,
    private val open: (Int) -> ByteSink?,
    private val close: (Int, Long) -> Unit,
) : ByteSink {
    private var position = 0L
    private var index = 0
    private var sink: ByteSink? = null
    private var opened = false
    private val crc = Crc32()

    init {
        for (i in offsets.indices) {
            if (sizes[i] < 0 || (i > 0 && offsets[i] < offsets[i - 1] + sizes[i - 1])) {
                throw ArchiveFormatException("folder ranges overlap or are out of order")
            }
        }
        settle()
    }

    /** Bytes written so far. */
    public val written: Long get() = position

    /** True once every range is whole. */
    public val complete: Boolean get() = index == offsets.size

    /** Open the range at the position, and close ranges that are whole, empty ones included. */
    private fun settle() {
        while (index < offsets.size) {
            if (!opened) {
                if (position < offsets[index]) return
                sink = open(index)
                opened = true
                crc.reset()
            }
            if (position < offsets[index] + sizes[index]) return
            close(index, crc.value())
            sink = null
            opened = false
            index++
        }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        var left = length
        while (left > 0) {
            if (index == offsets.size) { position += left; return }
            val start = offsets[index]
            if (position < start) {
                val skip = minOf(left.toLong(), start - position).toInt()
                position += skip; at += skip; left -= skip
                settle()
                continue
            }
            val n = minOf(left.toLong(), start + sizes[index] - position).toInt()
            crc.update(bytes, at, n)
            sink?.write(bytes, at, n)
            position += n; at += n; left -= n
            settle()
        }
    }
}
