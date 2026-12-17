# Module archivekodec-lzfse

Apple's LZFSE and LZVN decoders, `Lzfse` and `LzfseCodecs`: LZFSE streams (raw, LZVN and LZFSE
blocks, as `lzfse -encode` and Apple's Compression framework write them) and raw LZVN streams,
whole-array or streamed with a 256 KiB window. Decode only. It needs only `archivekodec-base`.
Ported from Apple's lzfse reference (BSD-3-Clause).
