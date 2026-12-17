# Module archivekodec-brotli

Brotli (RFC 7932): whole-array and streaming decode, and encode at qualities 0 and 1. It needs
`archivekodec-base`, and `archivekodec-flate` to unpack its static dictionary. Qualities 2 to 11
are in `archivekodec-brotli-encoder`; this module's `BrotliCodecs.BROTLI` rejects them.
