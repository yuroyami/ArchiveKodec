package io.github.yuroyami.archivekodec.codec.lz4

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * An LZ4 dictionary, as `lz4 -D file` takes one: content that blocks may match into as if it
 * came just before them. LZ4 matches reach back at most 64 KiB, so only the last 64 KiB of the
 * content given count, as with the `lz4` tool and liblz4's `LZ4_loadDict`.
 *
 * A frame written with a dictionary that has an [id] records it in its descriptor (the DictID
 * field), which decoders use to pick the dictionary; the `lz4` tool writes no ID and reads frames
 * whatever ID they name. Instances are immutable.
 */
public class Lz4Dictionary private constructor(content: ByteArray, id: Long?) {
    private val bytes: ByteArray = content

    /** The ID recorded in frames written with this dictionary, 0 to 2^32 - 1, or null for none. */
    public val id: Long? = id

    /** The bytes kept: the last 64 KiB of the content given, at most. */
    public val size: Int get() = bytes.size

    /** A copy of the bytes kept. */
    public fun toByteArray(): ByteArray = bytes.copyOf()

    internal val content: ByteArray get() = bytes

    /** Compare the content and the ID. */
    override fun equals(other: Any?): Boolean = other is Lz4Dictionary && id == other.id && bytes.contentEquals(other.bytes)

    /** Hash the content and the ID. */
    override fun hashCode(): Int = 31 * bytes.contentHashCode() + (id?.hashCode() ?: 0)

    /** Describe the size and the ID. */
    override fun toString(): String = "Lz4Dictionary(size=$size" + (id?.let { ", id=$it" } ?: "") + ")"

    /** Construction. */
    public companion object {
        /** The most content a dictionary keeps: 64 KiB, the farthest an LZ4 match reaches. */
        public const val MAX_SIZE: Int = 64 * 1024

        /** The IDs a frame descriptor records. */
        @JvmField public val IDS: LongRange = 0L..0xFFFFFFFFL

        /**
         * A dictionary of the last 64 KiB of [content], as `lz4 -D` loads its file. With an [id],
         * frames written with it record that ID. The content is copied.
         */
        @JvmStatic
        @JvmOverloads
        public fun of(content: ByteArray, id: Long? = null): Lz4Dictionary {
            require(id == null || id in IDS) { "LZ4 dictionary ID $id is outside $IDS" }
            val start = maxOf(0, content.size - MAX_SIZE)
            return Lz4Dictionary(content.copyOfRange(start, content.size), id)
        }
    }
}
