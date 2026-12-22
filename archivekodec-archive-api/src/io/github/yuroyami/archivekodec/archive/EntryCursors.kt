package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** A forward pass over an archive that decodes as it goes. */
@ArchiveKodecSpi public interface EntryCursor {
    /** The entry this stands at, counted from 0, or -1 before the first. */
    public val index: Int

    /** Move to the next entry, or return false at the end. */
    public fun next(): Boolean

    public fun close()
}

/**
 * The passes a reader keeps between reads: a read of a later entry goes on from the pass that
 * stands nearest before it, so reading in order decodes the archive once, and only a read of an
 * earlier entry makes [open] start a new pass. At most two are kept, one for reading ahead and one
 * for going back to a hard link's data.
 */
@ArchiveKodecSpi public class EntryCursors<C : EntryCursor>(private val open: () -> C) {
    private val idle = ArrayList<C>()

    /** Run [block] on a pass that stands before the data of entry [index], and keep it unless that fails. */
    public fun <T> visit(index: Int, block: (C) -> T): T {
        val cursor = take(index)
        val result = try {
            block(cursor)
        } catch (error: Throwable) {
            cursor.close()
            throw error
        }
        keep(cursor)
        return result
    }

    /** A pass that stands before the data of entry [index]; give it back with [keep], or close it. */
    public fun take(index: Int): C {
        val cursor = idle.filter { it.index < index }.maxByOrNull { it.index }?.also { idle.remove(it) } ?: open()
        try {
            while (cursor.index < index) check(cursor.next()) { "the archive ended before entry $index, which it listed" }
        } catch (error: Throwable) {
            cursor.close()
            throw error
        }
        return cursor
    }

    /** Keep [cursor] for a later read. Of too many, the one furthest back goes. */
    public fun keep(cursor: C) {
        idle += cursor
        if (idle.size > MAX_IDLE) idle.minByOrNull { it.index }!!.also { idle.remove(it) }.close()
    }

    public fun close() {
        for (cursor in idle) cursor.close()
        idle.clear()
    }

    private companion object {
        const val MAX_IDLE = 2
    }
}
