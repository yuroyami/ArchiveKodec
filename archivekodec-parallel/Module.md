# Module archivekodec-parallel

Compression and decompression on several threads, for the formats whose pieces are
independent. It depends on the core's `archivekodec-base` and on kotlinx-coroutines.

- `ParallelCodecs.compress` encodes the chunks of zstd, LZ4, lzip and LZNT1 streams and the
  blocks of xz streams at once, and gives the bytes the codec's own encoder session writes, byte
  for byte. Other codecs run their session on one thread.
- `ParallelCodecs.decompress` decodes zstd frames and xz blocks at once when each declares its
  size. The total is checked against the `ArchiveLimits` before any piece is decoded, and each
  piece must give exactly its declared size. Other streams are decoded on one thread.

Both are `suspend` functions that take the number of pieces in work at a time and a
dispatcher, `Dispatchers.Default` by default. Builds for the same targets as the core; on JS
and Wasm the default dispatcher is one thread, so the results are the same without the speed.
