package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Settings of the brotli encoder: brotli's qualities. Create one with `BrotliOptions { quality = 11 }`.
 *
 * - [quality] N makes the choices `brotli -q N` makes (brotli 1.1.0): 0 and 1 compress
 *   fragments with a hash table in one or two passes, 2 to 4 use quick hashers and the static
 *   dictionary, 5 to 9 hash chains with literal context modeling, and 10 and 11 a binary tree,
 *   a shortest-path parser and the block splitter and histogram clustering of the reference.
 *   `compress` produces the bytes of `brotli -q N` on a file of the same content. The default
 *   is 11, the tool's own. Without options, the full codec's `compress` uses 11 too, but its
 *   sessions use 1, since a session at 11 needs about 128 MiB; and this module's own codec,
 *   which encodes only 0 and 1, uses 1.
 * - [window] is `lgwin`, 10 to 24: the window is 2^window - 16 bytes. When null, `compress`
 *   shrinks it to the input as the command-line tool does, and a session uses 22.
 * - [largeWindow] false: brotli's large-window extension, which RFC 7932 decoders refuse; see there.
 *
 * A session encodes as `brotli -q N -w 22` does on a pipe, whatever the sizes of the writes: it
 * does not know the size, and qualities 0 and 1 compress the input in 512 KiB pieces as the tool
 * reads them. A flush ends the pending meta-block and pads the stream to a byte, as brotli's
 * `BROTLI_OPERATION_FLUSH` does.
 *
 * Memory, besides the input and the output, at window 22 (a session's): qualities 0 and 1 hold
 * about 2 MiB (a hash table of 128 or 512 KiB and a 512 KiB piece of input). Qualities 2 to 11
 * hold a ring buffer of 2^(window + 1) bytes (8 MiB) and the match finder: 256 KiB at qualities
 * 2 and 3, 512 KiB at 4 (4 MiB for inputs from 1 MiB), 1, 2, 8, 16 and 32 MiB at 5 to 9, and 8
 * bytes per window byte (32 MiB) at 10 and 11. From quality 4 a meta-block of up to 2^(window +
 * 1) bytes is held as commands until it is written. Measured on the JVM, a session needs about
 * 14 MiB of heap at qualities 2 and 3, 36 at 4 to 6, 72 at 9, 112 at 10 and 128 at 11.
 *
 * Qualities 2 to 11 need `archivekodec-brotli-encoder` (the core `Codecs.BROTLI` includes it):
 * this module's `BrotliCodecs.BROTLI` encodes 0 and 1 and throws IllegalArgumentException for more.
 *
 * Instances are immutable.
 */
public class BrotliOptions private constructor(builder: Builder) : CodecOptions {
    /** The quality, 0 to 11, numbered as brotli's. */
    public val quality: Int = builder.quality

    /** The window bits, 10 to 24 (10 to 30 with [largeWindow]), or null for the tool's choice. */
    public val window: Int? = builder.window

    /**
     * Write brotli's large-window stream (`brotli --large_window=N`, or libbrotli's
     * `BROTLI_PARAM_LARGE_WINDOW`): [window] may be 10 to 30, for matches up to 1 GiB back, and the
     * stream starts with the large-window header, whatever the window. Such streams are not RFC
     * 7932: only decoders that opt in read them (`BrotliCodecs.decoder(largeWindow = true)`, `brotli -d`),
     * not browsers nor the default decoder. When [window] is null, `compress` picks the smallest
     * window that covers the input, up to 30.
     *
     * As in brotli, qualities 0 to 2 ignore it: they write an ordinary stream with a window of at
     * most 24. From quality 3 the output is that of `brotli -q N --large_window=W` for W from 25
     * to 30. The encoder holds a ring buffer of up to 2^(window + 1) bytes, as much as the input
     * fills; qualities 10 and 11 add 8 bytes per input byte, and qualities 3 to 9 a 64 MiB table
     * for windows over 24.
     */
    public val largeWindow: Boolean = builder.largeWindow

    init {
        require(quality in QUALITIES) { "brotli quality $quality is outside $QUALITIES" }
        val windows = if (largeWindow) LARGE_WINDOWS else WINDOWS
        window?.let { require(it in windows) { "brotli window $it is outside $windows" + if (largeWindow) "" else " (set largeWindow for up to 30)" } }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [BrotliOptions.quality]; initially 11. */
        public var quality: Int = DEFAULT_QUALITY

        /** See [BrotliOptions.window]; initially null. */
        public var window: Int? = null

        /** See [BrotliOptions.largeWindow]; initially false. */
        public var largeWindow: Boolean = false

        internal constructor(source: BrotliOptions) : this() {
            quality = source.quality
            window = source.window
            largeWindow = source.largeWindow
        }

        /** Snapshot the settings. */
        public fun build(): BrotliOptions = BrotliOptions(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): BrotliOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is BrotliOptions && quality == other.quality && window == other.window &&
        largeWindow == other.largeWindow

    /** Hash every setting. */
    override fun hashCode(): Int = quality * 31 + (window ?: 0) + (if (largeWindow) 1 shl 20 else 0)

    /** Describe every setting. */
    override fun toString(): String = "BrotliOptions(quality=$quality, window=$window" + (if (largeWindow) ", largeWindow=true" else "") + ")"

    /** Defaults and builder-based construction. */
    public companion object {
        internal const val DEFAULT_QUALITY = 11

        /** The qualities [quality] takes. */
        @JvmField public val QUALITIES: IntRange = 0..11

        /** The window bits [window] takes. */
        @JvmField public val WINDOWS: IntRange = 10..24

        /** The window bits [window] takes with [largeWindow]. */
        @JvmField public val LARGE_WINDOWS: IntRange = 10..30

        /** Quality 11, the window from the input. */
        @JvmField public val DEFAULT: BrotliOptions = Builder().build()

        /** Build options, for example `BrotliOptions { quality = 11 }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): BrotliOptions = Builder().apply(configure).build()
    }
}
