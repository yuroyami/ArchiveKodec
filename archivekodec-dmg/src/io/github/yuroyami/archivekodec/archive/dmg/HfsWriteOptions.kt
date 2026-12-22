package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The writer's settings. */
public class HfsWriteOptions private constructor(builder: Builder) {
    /** HFSX, with names in binary order, rather than HFS+ (the default), with case folded. */
    public val caseSensitive: Boolean = builder.caseSensitive

    /** The volume name, the root folder's (default `Untitled`); up to 255 UTF-16 units. */
    public val volumeName: String = builder.volumeName

    /** The allocation block size: 4096 (the default) or another power of two from 512 to 65536. */
    public val blockSize: Int = builder.blockSize

    /** The volume size in bytes (whole blocks of it), or null for the least that holds the entries. */
    public val size: Long? = builder.size

    /**
     * Refuse an entry whose metadata HFS+ cannot hold, instead of dropping it. [HfsWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    init {
        require(volumeName.isNotEmpty() && volumeName.length <= 255 && ':' !in volumeName && volumeName.none { it.code == 0 }) {
            "HFS+: the volume name is empty, longer than 255, or holds : or NUL"
        }
        require(blockSize in 512..65536 && blockSize and (blockSize - 1) == 0) { "HFS+: the block size is a power of two from 512 to 65536, not $blockSize" }
        require(size == null || size > 0) { "HFS+: the size is not positive" }
    }

    /** Mutable settings for [HfsWriteOptions]. */
    public class Builder public constructor() {
        /** See [HfsWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [HfsWriteOptions.caseSensitive]. */
        public var caseSensitive: Boolean = false

        /** See [HfsWriteOptions.volumeName]. */
        public var volumeName: String = "Untitled"

        /** See [HfsWriteOptions.blockSize]. */
        public var blockSize: Int = 4096

        /** See [HfsWriteOptions.size]. */
        public var size: Long? = null

        internal constructor(options: HfsWriteOptions) : this() {
            strict = options.strict
            caseSensitive = options.caseSensitive
            volumeName = options.volumeName
            blockSize = options.blockSize
            size = options.size
        }

        /**
         * The settings as [HfsWriteOptions].
         * @throws IllegalArgumentException for a volume name, block size or size HFS+ does not take.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): HfsWriteOptions = HfsWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException as [Builder.build] throws it.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): HfsWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "HfsWriteOptions(strict=$strict, caseSensitive=$caseSensitive, volumeName=\"${describeName(volumeName)}\", blockSize=$blockSize, size=$size)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** HFS+ (case folded), 4 KiB blocks, `Untitled`, as small as the entries allow. */
        @JvmField public val DEFAULT: HfsWriteOptions = Builder().build()

        /**
         * Configure settings, for example `HfsWriteOptions { caseSensitive = true }`.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): HfsWriteOptions = Builder().apply(configure).build()
    }
}
