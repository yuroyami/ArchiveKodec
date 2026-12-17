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

`benchmarks/native/bench.c` links the system's libraries (zlib, libdeflate, libzstd, liblz4,
liblzma, libbz2, libbrotli; PPMd and LZO from the 7-Zip and lzo2 packages where present) and
times the same operations on the same inputs as the Kotlin harness: decode and encode at the
levels both sides have, best of N runs of CPU time, single thread. It is built with `cc -O2`
by `benchmarks/native.py`, which then runs the Kotlin harnesses (`--profile full`, Silesia and
Canterbury) and writes `docs/speed.md`: per codec, operation and platform, MB/s and the ratio
to native, with the library versions and the machine.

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
2. **JVM checksums** (S): CRC-32 and Adler-32 through `java.util.zip`, CRC-32C through a
   multi-release jar (Java 9+ `java.util.zip.CRC32C`), slicing-by-16 on the other platforms.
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
