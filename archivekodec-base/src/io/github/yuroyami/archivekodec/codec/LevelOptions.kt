package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * A compression level, which every encoder with levels accepts as well as its own options class:
 * `codec.compress(data, LevelOptions(9))` is `DeflateOptions { level = 9 }` for DEFLATE, zlib and
 * gzip, and `Bzip2Options { level = 9 }` for bzip2. [Encoder.levels] gives each codec's range,
 * numbered as its reference tool numbers them; null means the codec has no levels and rejects
 * these options. The other settings are each codec's defaults. Instances are immutable.
 */
public class LevelOptions(
    /** The level, within the codec's [Encoder.levels]. */
    public val level: Int,
) : CodecOptions {
    /** Compare the level. */
    override fun equals(other: Any?): Boolean = other is LevelOptions && level == other.level

    /** Hash the level. */
    override fun hashCode(): Int = level

    /** Describe the level. */
    override fun toString(): String = "LevelOptions(level=$level)"
}

/**
 * [options]' level, checked against [Encoder.levels].
 * @throws IllegalArgumentException if this encoder has no levels or the level is out of range.
 */
@InternalArchiveKodecApi
public fun Encoder.checkedLevel(options: LevelOptions): Int {
    val range = levels ?: throw IllegalArgumentException("$id has no compression levels")
    require(options.level in range) { "$id levels are ${range.first} to ${range.last}, not ${options.level}" }
    return options.level
}
