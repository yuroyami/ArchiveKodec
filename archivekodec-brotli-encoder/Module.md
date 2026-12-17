# Module archivekodec-brotli-encoder

Brotli (RFC 7932) encoder qualities 2 to 11, ported from brotli 1.1.0 and byte-identical with it:
hash chains, the static dictionary, block splitting and context modelling, and at 10 and 11 the
binary tree and shortest-path parser. `BrotliEncoderCodecs.BROTLI` takes every quality, 0 to 11;
it needs `archivekodec-brotli`, whose decoder and qualities 0 and 1 it shares. The core
`archivekodec` depends on this module, and its `Codecs.BROTLI` is this codec.
