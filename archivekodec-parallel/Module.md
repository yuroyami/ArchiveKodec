# Module archivekodec-parallel

Compression and decompression on several threads, for the formats whose pieces are
independent. It depends on the core's `archivekodec-base` and `archivekodec-archive-api`, and on
kotlinx-coroutines.

- `ParallelCodecs.compress` cuts the input into chunks, and encodes the frames of zstd and LZ4, the
  members of lzip, the blocks of xz, the streams of bzip2 and the chunks of LZNT1 at once. The
  output does not depend on the number of threads. Other codecs run their session on one thread.
- `ParallelCodecs.decompress` decodes zstd frames and xz blocks at once when each declares its
  size, with the total checked against the `ArchiveLimits` before any piece is decoded, and the
  blocks of any bzip2 file, with the total checked as each block finishes. If a piece fails,
  the whole stream is decoded on one thread, so the result or the error is the usual one.
  Other streams are decoded on one thread.

- `ParallelArchives.read` reads the entries of a ZIP, 7z or other archive held in memory on
  one reader per worker. The files of one 7z folder stay on one worker, so each folder is
  decoded once. An `ExtractionBudget` caps the total; if any entry fails, the entries are read
  again on one reader, so the result or the error is that of a loop of `read`.

- `ParallelArchives.write` writes a ZIP or 7z from `ZipWriter.staged` or `SevenZipWriter.staged`:
  the entries or folders are compressed at once, and the archive is the writer's own bytes.

All are `suspend` functions that take the number of pieces in work at a time and a
dispatcher, `Dispatchers.Default` by default. Builds for the same targets as the core; on JS
and Wasm the default dispatcher is one thread, so the results are the same without the speed.
