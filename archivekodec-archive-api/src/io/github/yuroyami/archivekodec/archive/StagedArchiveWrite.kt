package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi

/**
 * An archive write cut into pieces that encode independently, such as the entries of a ZIP or
 * the folders of a 7z, and an assembly that joins them: [encodePiece] for every index from 0
 * until [pieceCount], in any order, then [assemble]. Whatever the order, the archive is the
 * same bytes; [writeInOrder] is the one-thread path. archivekodec-parallel encodes the pieces
 * at once.
 *
 * Calls to [encodePiece] for different indices may run on several threads at once; [assemble]
 * must follow them all, after a happens-before edge such as joining the threads or coroutines.
 * A staged write is used once.
 *
 * Calling a staged write is stable. Implementing one requires opting in to
 * [ArchiveKodecImplementationApi], because members may be added to this interface.
 *
 * Threads: different pieces may be encoded on different threads at once; `assemble` must come after all of them, once the threads are joined (docs/threads.md).
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface StagedArchiveWrite {
    /** The pieces to encode. */
    public val pieceCount: Int

    /**
     * Encode piece [index] and keep the result for [assemble].
     * @throws ArchiveException as the format's writer throws it for this piece.
     * @throws IllegalArgumentException as the format's writer throws it for this piece.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun encodePiece(index: Int)

    /**
     * The archive, from every encoded piece.
     * @throws IllegalStateException if a piece was not encoded.
     * @throws ArchiveException if the archive cannot be assembled, such as when it is too large.
     */
    @Throws(ArchiveException::class)
    public fun assemble(): ByteArray

    /** Every piece in order on this thread, then [assemble]. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun writeInOrder(): ByteArray {
        for (index in 0 until pieceCount) encodePiece(index)
        return assemble()
    }
}
