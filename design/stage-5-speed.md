# Stage 5: speed

Issue #154, Stage 5. Done when each codec has a published ratio to native per platform, and none
is worse than 2x on decode or 3x on encode on the JVM and Kotlin/Native without a written reason.

## Where it is

The smoke benchmarks (`benchmarks/run.py`) time every codec on four platforms against our own
baseline, which catches regressions but says nothing about native speed. The issue's numbers,
taken by hand, put zstd decode and encode 9 and 11 times behind native and LZ4 decode 7 times.
Checksums run in pure Kotlin on the JVM, where `java.util.zip` has intrinsics.

## Design

### D1. The native reference

`benchmarks/native/bench.c` links the system's libraries (zlib, libzstd, liblzma, libbrotli,
liblz4, libbz2, libsnappy) and times one codec at one level on one input: encode and decode,
single thread, CPU time, warm-up then the best of N samples, the same procedure as the Kotlin
harness. It writes the stream it encoded, and the Kotlin side's `speed` suite
(`benchmarks/run.py --suite speed`) decodes that same stream and encodes at the same level, so
both sides do the same work on the same bytes. `benchmarks/native.py` builds the bench with
`cc -O2`, runs both halves on each corpus (the Canterbury Corpus concatenated, with `--profile
full` the large Canterbury files, and Silesia when `ARCHIVEKODEC_SILESIA` points at it, as for
the corpus tests), and writes `docs/speed.md`: per corpus and operation, native's MB/s and ours
per platform with the ratio, the library versions and the machine. Rows over D2 are marked and
carry their reason from `benchmarks/speed-reasons.json`. PPMd and LZO have no system library
with a buffer API and are left out.

### D2. The bar

Judged on the pure core, as the owner decided: decode within 2 times native and encode within 3
times on the JVM and linuxX64, per codec at its default and at the levels that matter (zstd 1, 3,
19; xz 6; DEFLATE 6 and 9; brotli 1, 5, 11; LZ4 1 and 9; bzip2 9). JS and Wasm get their ratios
published, without a bar. A row over the bar carries its reason in `docs/speed.md`.

### D3. Shared decoder work

One set of primitives in `base`, used by every entropy decoder:

- a 64-bit bit buffer refilled 8 bytes at a time on the JVM and Native, 32-bit on JS (Kotlin/JS
  `Long` is emulated), behind one inline API chosen per platform source set;
- multi-symbol Huffman tables (two literals per lookup where both fit the table's bits) for
  DEFLATE, Deflate64, brotli, zstd literals and bzip2;
- long matches copied with `copyInto` (non-overlapping runs) and pattern doubling for short
  overlapping distances;
- reusable decoder state: a session keeps its tables and window instead of allocating per call.

### D4. Parallel and accelerated paths stay outside the core

`archivekodec-parallel` (coroutines) splits work where the formats allow it: gzip members, xz
blocks, zstd frames, bzip2 blocks, ZIP entries and 7z folders, both ways. Accelerator modules,
approved by the owner on three conditions (OS- or runtime-shipped libraries only, `ArchiveLimits`
enforced exactly as the pure path, proven by the same parity tests; Linux stays pure), are
`archivekodec-accel-apple` (the Compression framework: zlib, LZMA, LZ4, LZFSE) and
`archivekodec-accel-node` (Node's zlib, brotli). Neither counts toward D2.

## Plan

1. **Native harness and report** (M): D1, and a first `docs/speed.md` that ranks the gaps.
2. **JVM checksums** (S): CRC-32 and Adler-32 through `java.util.zip` (already so), CRC-32C
   through `java.util.zip.CRC32C` where the runtime has it, found by reflection once, which
   keeps the jar Java 8 compatible without a multi-release jar; slicing-by-16 on the other
   platforms.
3. **Shared decoder work** (L): D3, applied codec by codec, each with its before and after.
4. **zstd** (L): decode first (sequence decoding with the 64-bit buffer, literal streams decoded
   four at a time, `copyInto` matches), then encode (the match finders' inner loops).
5. **LZ4 decode** (M): wide copies and the fast path for literals and matches that end far from
   the buffer's end.
6. **bzip2 sort** (M): a suffix-array construction (SA-IS or divsufsort's design) in place of
   prefix doubling for the block sort, the same output.
7. **The rest of the gaps** (L): every row still over D2 after 3 to 6, worst first.
8. **Parallel module** (L): D4's `archivekodec-parallel`, output byte-identical to the
   single-thread encoders where the format allows (xz blocks, zstd frames and bzip2 blocks are
   independent by construction; gzip members concatenate).
9. **Accelerator modules** (L): D4, each passing the pure path's parity and limit tests.
10. **Close**: `docs/speed.md` regenerated, every row within D2 or explained, the smoke baseline
    re-recorded.

## Progress

- Steps 1 and 2 are in place: `bench.c`, `native.py` and the `speed` suite run end to end
  (checked on the JVM with zstd, LZ4, xz and CRC-32), CRC-32C goes through the JDK, and the
  table CRCs read 16 bytes a step. First JVM ratios on Canterbury, native's MB/s over ours:
  zstd decode 7 to 10, LZ4 decode 6, xz decode 2, zstd -3 encode 4.5, LZ4 -1 encode 2.2.
- Step 4, zstd decode (Canterbury smoke, MB/s): the backward bit reader keeps a 64-bit cache
  and reloads it only when a read leaves it; the sequence loop runs on local copies of its
  tables; matches copy with `copyInto`, `fill` or pattern doubling (`LzOutput.copy`), and the
  output buffer is sized from the frame's content size. JVM level 1/3/19 went from 185/230/227
  to 333/352/324; linuxX64 is 244/237/215. Still 3.6 to 4.8 times native on the JVM and 5.3 to
  6.2 on linuxX64; the rest is step 7. Tried and dropped: a 32-bit reader path for JS (every
  form cost Kotlin/Native 10 to 15 percent through `BackwardBits`), decoding the four literal
  streams interleaved (no change), and a byte loop for short matches (slower).
- Step 5, LZ4 decode: decoding straight into a reserved output buffer gave no measurable gain
  and broke the rule that a bad checksum does not copy the expanded output, so it was dropped.
  LZ4 decode stays about 5 times native on the JVM and 11 on linuxX64 (step 7).
- Step 6, bzip2 sort: a block whose rotations are all distinct, which is every block that is
  not one string repeated, is turned to its least rotation (found in O(n) by two racing
  candidates). That rotation is a Lyndon word, whose rotations sort as its suffixes do, so
  SA-IS (ported from the AtCoder Library, CC0) sorts n suffixes in linear time. A repeated
  block keeps prefix doubling, so equal rotations stay in the same order and every output
  byte is unchanged (the golden tests pass, and `RotationSortTest` compares both sorts, ties
  included). bzip2 -9 encode went from 3.36 to 1.72 times native on the JVM and from 4.32 to
  2.41 on linuxX64, both within the bar. A first version sorted the suffixes of the block
  written twice; it needed twice the memory and failed the 32 MiB heap test, so it was replaced.
- Step 7, Snappy: the decoder no longer scans a stream once before decoding it. It scans
  first only when the declared size is more than 64 / 3 of the input, more than any stream
  can expand to, so a false declaration still allocates nothing. The encoder extends matches
  four bytes per compare, rolls its hash word forward on a miss, and writes tags straight
  into its buffer. Output bytes are unchanged. Decode went from 2.04 to 1.13 times native on
  the JVM and from 2.39 to 1.55 on linuxX64; encode from 2.82 to 2.38 and from 3.89 to 3.05.
  Snappy's skipping after 32 misses was tried and dropped: no gain on Canterbury, 20 bytes
  larger.
- Step 7, LZ4: the encoder (level 1) reuses the word it hashed for the match check and writes
  sequences straight into its buffer, output unchanged: linuxX64 3.19 to 2.63 times native,
  JVM about 2.4. The decoder writes each block in place into the builder's storage (new
  `ByteArrayBuilder.storage` and `setSize`), and its limit check no longer captures the
  positions, which Kotlin boxed: linuxX64 decode 11 to 8 to 10 times native, the JVM 6.5 to
  5.8. Still over the bar; the reason is in `benchmarks/speed-reasons.json` (no unaligned wide
  copies in common Kotlin).
- Step 7, DEFLATE decode on linuxX64: Kotlin/Native does not inline the inflater's small
  helpers, so each literal paid calls to `fill` and `Output.ensure` that returned at once,
  and each length and distance a call to `bits` even with no extra bits. The tests now sit at
  the call sites. linuxX64 decode went from 2.53 and 2.45 times native (levels 6 and 9) to
  1.95 and 1.95; the JVM is unchanged at about 1.3. Found with callgrind on the release
  binary, which counts instructions per Kotlin function. The same tests in zstd's `LzOutput`,
  its bit reader's reload and xxHash64's word reads cut instructions but not time (the JVM
  lost 4 percent), so they were dropped.
- Step 7, CRC-32 on Kotlin/Native: the slicing-by-16 loop keeps its tables in locals and reads
  each word with `getIntAt` through a new internal `checksumWord` (expect/actual; the other
  platforms keep `readI32Le`). linuxX64 went from 1.29 to 1.91 GB/s; CRC-32C shares the loop.
  zlib's carry-less-multiply CRC stays about 2.7 times faster.
- Step 7, brotli decode: profiles put the time in the prefix-code lookups. An 8-byte refill and
  keeping the last two bytes in locals changed nothing measurable, so both were dropped.
- Reasons for the rows still over the bar after step 7 are in `benchmarks/speed-reasons.json`:
  LZ4 decode, zstd decode and encode at levels 1 and 3, brotli decode, CRC-32 on linuxX64.
- Step 7, xz decode on linuxX64: the range decoder called `normalize` after every bit, and
  Kotlin/Native does not inline it; the bit now tests `range ushr 24 == 0` itself. linuxX64
  decode went from 2.10 to 1.72 times native; the JVM is unchanged within noise (1.6 to 1.7).
- Step 8, first part: the new `archivekodec-parallel` module (kotlinx-coroutines, every target
  of the core). `ParallelCodecs.compress` encodes at once the chunks the encoder sessions
  already make independent: zstd, LZ4, lzip and LZNT1 frames or members (`ChunkedEncoderSession`)
  and xz blocks. It goes through a new internal `IndependentChunks` interface on the session,
  so the output is the session's, byte for byte, which the tests check over sizes around the
  chunk boundaries. `ParallelCodecs.decompress` splits through a new internal
  `SplittableDecoder`: zstd frames that declare their content size, and the blocks of a single
  xz stream through its index. The declared total goes through `checkOutputSize` and
  `checkRatio` before any part is decoded, and each part must give exactly its size. Other
  codecs and layouts (several xz streams, padding, zstd frames without a size) run on one
  thread. A 32 MiB Canterbury repeat on 4 cores, JVM: zstd encode 454 to 128 ms against the
  session, decode 232 to 50 ms; LZ4 encode 158 to 59 ms. A stream written by `compress` in one
  frame has nothing to split. Left for the rest of step 8: bzip2 blocks, gzip members on
  decode, ZIP entries and 7z folders.
- Step 8, bzip2: the encoder session already wrote one stream per block of input, as pbzip2
  does, so it implements `IndependentChunks` and `ParallelCodecs.compress` encodes the streams at
  once (16 MiB of Canterbury, 4 cores, JVM: 1,162 to 379 ms). Decoding splits any bzip2 file,
  a single stream from `bzip2` included, into its blocks: `Bzip2Blocks` searches the bits for
  the 48-bit block and end-of-stream signatures, checks each stream's CRC against its blocks'
  CRCs, and decodes a block as a one-block stream it builds around it (474 to 162 ms; the
  search takes 12). Blocks declare no size, so `StreamPart.UNKNOWN_SIZE` parts are checked
  against the limits as each finishes, and pass them by at most a block's 46 MB per piece in
  work. Any part that fails, a signature found inside a block's data included, sends the whole
  stream to the one-thread decoder, so the result or the error is always the one
  `Codec.decompress` gives; zstd and xz parts now fall back the same way.
- Step 8, gzip: a session writes one member, and pigz's layout (one member, each chunk primed
  with the previous 32 KiB and ended by a sync flush) is not that member's bytes, so gzip stays
  on one thread both ways until a session writes that layout. A member's decoded size is only
  known after its DEFLATE data, so members cannot be found without decoding.
- Step 8, archive reads: `ParallelArchives.read` takes a `FormatSpec` (`ZipReader.FORMAT`,
  `SevenZipReader.FORMAT` or one from a registry) and the archive's bytes, and reads the chosen
  entries on one reader per worker over a shared `ByteArrayRandomAccessSource`, whose reads may
  run at once; readers themselves are not thread-safe. A new internal `DecodeGroups`, which
  `SevenZipReader` implements with each file's folder, keeps the files of one folder on one
  worker, so each folder is still decoded once. Eight 2.8 MB files, 4 cores, JVM: 7z with a
  folder per file 299 to 91 ms, ZIP 63 to 28 ms. Any failure reads the entries again on one
  reader, as for the codecs.
- Step 8, archive writes (the owner approved the public API): a new `StagedArchiveWrite` in
  `archivekodec-archive-api` cuts a write into pieces that encode independently and an assembly
  (`encodePiece` for each index, in any order and on any thread, then `assemble`; `writeInOrder`
  is the one-thread path). `ZipWriter.staged` makes each entry a piece, and `writeEntries` now
  runs through it. `SevenZipWriter.staged` makes each folder a piece: it chooses the folders by
  `put`'s rules, encodes each with a writer of its own that shares the key and salt, and lays
  them out and finishes as the streaming writer does; `writeEntries` still streams, and the
  tests show the staged bytes are its bytes, BCJ2, filters, unsolid and size-limited folders
  included. `ParallelArchives.write` encodes the pieces at once. Eight 2.8 MB files, 4 cores,
  JVM: ZIP 1,262 to 354 ms, 7z with a folder per file 10,929 to 3,007 ms. Encrypted 7z folders
  draw their IVs in whatever order they run, so only the in-order write matches a fixed random
  source byte for byte. Step 8 is done.
- Step 9, Node: the new `archivekodec-accel-node` (JS only) wraps the pure DEFLATE, zlib, gzip
  and brotli codecs. `decompress(data, limits)` calls Node's `*Sync` functions with
  `maxOutputLength` set to what the limits allow and keeps the result only when
  `engine.bytesWritten` covers the whole input; anything else (trailing bytes, which Node
  ignores, an error, the cap reached) decodes again with the pure codec, so the output and the
  errors are the pure codec's. The tests check that over valid streams of 0 to 300 KB, 300
  damaged streams per codec, joined gzip members and every kind of limit. Plain-level encoding
  goes to Node (its bytes, not ours); streaming stays pure. 4 MB of text, Node 22 on this host,
  ms pure to Node: DEFLATE decode 22 to 6, encode at 6 110 to 21; gzip 22 to 7 and 117 to 24;
  brotli decode 64 to 6, encode at 5 937 to 34. The abi-check and dokka plugins need a JVM
  platform, so both are off for this module.
- Step 9, Apple, libz: the new `archivekodec-accel-apple` (the nine Apple targets only) wraps the
  pure DEFLATE, zlib and gzip codecs over the system libz, through Kotlin/Native's
  `platform.zlib`, which links `libz.dylib` and bundles nothing. `decompress(data, limits)`
  inflates into at most one byte more than the limits allow and keeps the result only when libz
  reached the end of the stream (of every gzip member, read one after another as libz's own
  gunzip does) with no input left over and no more output than allowed; anything else (trailing
  bytes, an error, a preset dictionary, the cap passed) decodes again with the pure codec, so the
  output and the errors are the pure codec's, as with Node. The tests are accel-node's (valid
  streams of 0 to 300 KB both ways, 300 damaged streams per codec, joined members, every kind of
  limit), plus checks that libz itself takes valid streams and refuses trailing bytes, truncation,
  a preset dictionary and output one byte over the cap. Plain-level encoding goes to libz (its
  bytes); streaming stays pure. The klibs of all nine targets compile on Linux; the tests run
  only on a Mac, in CI's Apple lane (macosArm64, the iOS simulator, and the tvOS and watchOS
  simulators). The abi-check and dokka plugins need a JVM platform, so both are off, as for
  accel-node. No speed figures yet: they need a Mac.
- Step 9, Apple, Compression framework: LZFSE, LZ4 and LZMA through Apple's Compression
  framework need its bindings, which Kotlin/Native's Linux distribution does not have. They are
  left for a session on a Mac, in the same module, under the same conditions and tests.
- Step 10: `docs/speed.md` is regenerated on all four platforms from one run, and every row over
  the bar on the JVM or linuxX64 has its reason in `benchmarks/speed-reasons.json`. The five
  rows that a faster runner put just over the bar on linuxX64 (DEFLATE decode, brotli level 1
  and Snappy encode, Adler-32, all within 6 percent of it) are explained as such.
  `native.py --from-saved` writes the report again from the saved measurements after a reason
  changes. The smoke baseline is re-recorded on all four platforms. Stage 5 is done, except the
  Compression framework part of `archivekodec-accel-apple`, which needs a Mac.
