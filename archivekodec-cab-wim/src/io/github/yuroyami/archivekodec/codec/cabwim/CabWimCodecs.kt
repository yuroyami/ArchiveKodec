package io.github.yuroyami.archivekodec.codec.cabwim

import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-cab-wim`, for a consumer that depends on this module alone.
 * [register] adds them to a registry; each member is the same object as the core's `Codecs`
 * member of the same name.
 */
public object CabWimCodecs {
    /**
     * LZX in a cabinet folder's form, with a 2 MiB window (`LzxOptions` sets another, which
     * [decoder] decodes), at wimlib's levels 1 to 100 (50 by default) and without E8 translation
     * unless asked; decoding accepts translated streams. The core's `Codecs.LZX` is this codec.
     */
    @JvmStatic
    public val LZX: Codec get() = LzxCodec

    /**
     * XPRESS Huffman as [MS-XCA] specifies it, at wimlib's levels 1 to 100 (50 by default). The
     * core's `Codecs.XPRESS_HUFFMAN` is this codec.
     */
    @JvmStatic
    public val XPRESS_HUFFMAN: Codec get() = XpressHuffmanCodec

    /** LZNT1 as [MS-XCA] specifies it. The core's `Codecs.LZNT1` is this codec. */
    @JvmStatic
    public val LZNT1: Codec get() = Lznt1Codec

    /** Every codec of this module: LZX, XPRESS_HUFFMAN, LZNT1. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZX, XPRESS_HUFFMAN, LZNT1)

    /**
     * A decoder for LZX streams that were encoded with [lzx], of which only `LzxOptions.windowBits`
     * matters here: [LZX] decodes the 2 MiB window. Register it with `CodecRegistry.withDecoder`.
     */
    @JvmStatic
    public fun decoder(lzx: LzxOptions): Decoder =
        if (lzx.windowBits == 21) LzxDecoding.DEFAULT else LzxDecoding(lzx.windowBits)

    /**
     * [registry] with this module's codecs added: LZX, XPRESS Huffman and LZNT1. The CAB and WIM
     * readers decode their methods themselves and need no registration.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-cab-wim", SpiVersion.CURRENT, registry).with(LZX).with(XPRESS_HUFFMAN).with(LZNT1)
}
