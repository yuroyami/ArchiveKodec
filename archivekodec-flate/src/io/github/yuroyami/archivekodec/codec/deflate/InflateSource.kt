package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.PullSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.readU32Be
import io.github.yuroyami.archivekodec.util.readU32Le
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib

/** DEFLATE data in one of its framings, decoded as the caller reads it. Memory stays near 320 KiB. */
internal class InflateSource(source: ByteSource, limits: ArchiveLimits, private val framing: Framing, private val dictionary: ByteArray? = null) :
    PullSource(source) {
    enum class Framing { RAW, RAW64, ZLIB, GZIP }

    private val input = SourceBuffer(source)
    private val output = Inflate.Output.pull(limits)
    private var stream: Inflate.Steps? = null
    private var members = 0
    private var memberStart = 0L

    override fun step(): Boolean {
        val open = stream ?: begin() ?: return false
        if (open.step()) return true
        stream = null
        finish()
        return true
    }

    override fun take(into: ByteArray, offset: Int, length: Int): Int = output.take(into, offset, length)

    /** Read the header of the next stream; null when the input holds no other. */
    private fun begin(): Inflate.Steps? {
        when (framing) {
            Framing.GZIP -> {
                if (members > 0 && input.skipZeros()) return null
                Gzip.skipHeader(input)
                output.startChecksum(Crc32())
            }
            else -> {
                if (members > 0) {
                    if (!input.atEnd()) throw ArchiveFormatException("${framing.label()}: trailing bytes after stream", input.streamPosition)
                    return null
                }
                if (framing != Framing.ZLIB) {
                    dictionary?.let(output::preload)
                } else {
                    if (Zlib.skipHeader(input, dictionary)) output.preload(dictionary!!)
                    output.startChecksum(Adler32())
                }
            }
        }
        members++
        memberStart = output.produced
        return Inflate.Steps(input, output, deflate64 = framing == Framing.RAW64, origin = 0).also { stream = it }
    }

    /** Check the trailer of the stream that has ended, all of whose output is accounted for. */
    private fun finish() {
        when (framing) {
            Framing.GZIP -> {
                val trailer = ByteArray(8)
                input.readFully(trailer, 0, 8, "gzip trailer")
                if (readU32Le(trailer, 0) != output.checksumValue()) throw ArchiveFormatException("gzip: CRC-32 mismatch", input.streamPosition - 8)
                if (readU32Le(trailer, 4) != (output.produced - memberStart) and 0xFFFFFFFFL) {
                    throw ArchiveFormatException("gzip: ISIZE mismatch", input.streamPosition - 4)
                }
            }
            Framing.ZLIB -> {
                val trailer = ByteArray(4)
                input.readFully(trailer, 0, 4, "zlib Adler-32 trailer")
                if (readU32Be(trailer, 0) != output.checksumValue()) throw ArchiveFormatException("zlib: Adler-32 mismatch", input.streamPosition - 4)
            }
            else -> {}
        }
    }

    private fun Framing.label() = if (this == Framing.ZLIB) "zlib" else if (this == Framing.RAW64) "deflate64" else "deflate"
}
