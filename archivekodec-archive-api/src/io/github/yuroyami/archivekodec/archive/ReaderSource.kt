package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** Shared source ownership and clearable, typed metadata cache for built-in readers. */
@InternalArchiveKodecApi public class ReaderSource<T : Any>(source: RandomAccessSource) {
    private var owned: RandomAccessSource? = source
    private var cached: T? = null

    public val source: RandomAccessSource
        get() = owned ?: throw ArchiveClosedException("archive reader is closed")

    public fun metadata(parse: () -> T): T {
        source // Check before returning even previously cached metadata.
        return cached ?: parse().also {
            source // A source callback may have closed the reader during parsing.
            cached = it
        }
    }

    /**
     * Replace the owned source with [wrap]'s result, which takes ownership of the current one:
     * how a reader joins the volumes of a multi-volume archive once it knows it needs them. If
     * [wrap] fails, the current source stays owned here.
     */
    public fun replace(wrap: (RandomAccessSource) -> RandomAccessSource) {
        owned = wrap(source)
    }

    public fun close() {
        val releasing = owned ?: return
        owned = null
        cached = null
        releasing.close()
    }

    override fun toString(): String = owned?.toString() ?: "closed"
}
