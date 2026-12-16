package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * A PPMd var.H model of [memory] bytes and [maxOrder], as RAR 2.9 starts one in a PPMd block. The
 * RAR module decodes with it through [RarPpmdCoder]; the model itself stays in this module.
 */
@InternalArchiveKodecApi
public class RarPpmd(memory: Int, maxOrder: Int) {
    internal val model: Ppmd7 = Ppmd7(memory, maxOrder)
}

/** RAR 2.9's range decoder for PPMd, reading its bytes from [next]. */
@InternalArchiveKodecApi
public class RarPpmdCoder(next: () -> Int) {
    private val coder = RangeDecoderRar(next)

    /** Decodes one symbol of [model]: a byte, -1 for the end marker or -2 for a data error. */
    public fun decodeSymbol(model: RarPpmd): Int = model.model.decodeSymbol(coder)
}
