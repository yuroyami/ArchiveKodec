package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.CodecOptions

/**
 * A filter the xz encoder applies before LZMA2, in [LzmaOptions.filters]: [Delta] for samples
 * of a fixed width (audio, images), or [Branch] for executable code, whose relative branch
 * targets it makes absolute so repeated calls look alike. `xz -d` and every xz reader decode
 * them; LZMA, LZMA2 and lzip streams cannot carry them.
 *
 * A filter is also the [CodecOptions] of the matching 7z filter coder: the 7z writer's delta
 * coder takes a [Delta] for its distance, and each branch coder a [Branch] of its architecture
 * for its start offset.
 */
public sealed class XzFilter : CodecOptions {
    /** `xz --delta=dist=N`: each byte stored as its difference from the byte [distance] earlier, 1 to 256. */
    public class Delta(public val distance: Int) : XzFilter() {
        init {
            require(distance in 1..256) { "delta distance must be in 1..256, not $distance" }
        }

        /** Compare the distance. */
        override fun equals(other: Any?): Boolean = other is Delta && distance == other.distance

        /** Hash the distance. */
        override fun hashCode(): Int = distance

        /** Describe the filter. */
        override fun toString(): String = "Delta($distance)"
    }

    /**
     * `xz --x86` and the others: the branch filter for [architecture]. [startOffset] is the
     * position the first byte of each block takes for the conversion, a multiple of the
     * architecture's instruction alignment (`xz --x86=start=N`); 0 is xz's default.
     */
    public class Branch(public val architecture: BranchArchitecture, public val startOffset: Int = 0) : XzFilter() {
        init {
            require(startOffset >= 0 && startOffset % architecture.alignment == 0) {
                "start offset $startOffset must be a non-negative multiple of ${architecture.alignment} for $architecture"
            }
        }

        /** Compare the architecture and the offset. */
        override fun equals(other: Any?): Boolean = other is Branch && architecture == other.architecture && startOffset == other.startOffset

        /** Hash the architecture and the offset. */
        override fun hashCode(): Int = architecture.hashCode() * 31 + startOffset

        /** Describe the filter. */
        override fun toString(): String = "Branch($architecture, startOffset=$startOffset)"
    }
}

/** The instruction sets of [XzFilter.Branch], with their xz filter ids and alignments. */
public enum class BranchArchitecture(internal val id: Int, /** The instruction alignment a start offset must be a multiple of. */ public val alignment: Int) {
    /** 32- and 64-bit x86 (`--x86`). */
    X86(0x04, 1),

    /** Big-endian PowerPC (`--powerpc`). */
    POWER_PC(0x05, 4),

    /** Itanium (`--ia64`). */
    IA64(0x06, 16),

    /** 32-bit ARM (`--arm`). */
    ARM(0x07, 4),

    /** ARM-Thumb (`--armthumb`). */
    ARM_THUMB(0x08, 2),

    /** SPARC (`--sparc`). */
    SPARC(0x09, 4),

    /** 64-bit ARM (`--arm64`). */
    ARM64(0x0A, 4),

    /** RISC-V (`--riscv`, xz 5.6 and later). */
    RISC_V(0x0B, 2),
}
