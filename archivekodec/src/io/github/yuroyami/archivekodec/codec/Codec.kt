package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.ExperimentalArchiveImplementation

/**
 * A single compression codec: a reversible byte transform. Codecs take a whole array;
 * [decompress] can return a whole array or stream its output to a [ByteSink]. [decompress] takes an
 * [io.github.yuroyami.archivekodec.security.ArchiveLimits], so the decompression-bomb guard is part of the contract rather
 * than an option a caller can forget. Custom engines must enforce limits during
 * decoding, keep [id] stable, and document their thread-safety. Register one with
 * `CodecRegistry.DEFAULT.with(custom, zipMethod = 93)` and pass that registry to
 * [io.github.yuroyami.archivekodec.archive.zip.ZipReader]. The ZIP reader retains
 * header, output-size and CRC validation; it cannot bound a custom engine that
 * ignores the decoding limits.
 *
 * A codec is a [Decoder] and an [Encoder] for the same [id].
 *
 * Calling a codec is stable. Implementing one requires opting in to
 * [ExperimentalArchiveImplementation], because members may be added to this interface.
 */
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface Codec : Decoder, Encoder {
    /** Which codec this is. */
    override val id: CodecId
}
