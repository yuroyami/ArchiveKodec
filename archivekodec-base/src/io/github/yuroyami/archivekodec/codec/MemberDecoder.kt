package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * A decoder that can stop after one stream, for containers that hold compressed streams back to
 * back with other data after each, such as a Linux initramfs. Built-in decoders of gzip, bzip2,
 * LZMA, xz, lzop, LZ4 and zstd implement it.
 */
@InternalArchiveKodecApi public interface MemberDecoder {
    /**
     * Decode the one stream (a gzip member, a bzip2 or xz stream, a zstd or LZ4 frame, an LZ4
     * legacy stream, a `.lzma` or lzop file) at the start of [source] into [sink], and return how
     * many bytes of [source] it took. The decoder may read past the stream, so the caller resumes
     * from its own position plus that count, not from the source.
     *
     * @throws ArchiveException for malformed input, a limit, or a failure of the source or sink.
     */
    @Throws(ArchiveException::class)
    public fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long
}
