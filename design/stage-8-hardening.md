# Stage 8: hardening

Issue #154, Stage 8. Done when fuzzing has run for 30 days with no open finding and the
independent review's findings are closed.

## Where it is

- `ArchiveLimits` carries `maxDecoderMemory` (256 MiB by default) and the entry, total-size,
  ratio and count limits. Some decoders check their dictionary or model size against it
  (LZMA, LZMA2, PPMd, zstd window, brotli window); others allocate from header fields without
  a declared bound.
- Jazzer harnesses in `fuzz/src` (`ArchiveFuzzer`, `CodecFuzzer`), a nightly `fuzz.yml` and a
  PR smoke run. The nightly started counting on 2026-11-26; seven clean nights is a 0.2.1 item.
- `archivekodec-io`'s `extract` rejects absolute paths and `..` (zip-slip), and applies mode and
  times only.
- `SECURITY.md` exists. No SBOM, no provenance attestation, no reproducible-build check.

## Design

### D1. Declared decoder memory

Each `Decoder` and archive reader gets an internal `memoryFor(header...)`: a formula in the
header's fields (dictionary, window, model, block size, table sizes, the number of open
folders) giving the bytes it will hold at most. The decoder checks it against
`maxDecoderMemory` before the first allocation and fails with
`ArchiveLimitException(kind = DECODER_MEMORY, needed, allowed)`. A shared test,
`DecoderMemoryTest`, runs every decoder on inputs at the largest legal header values under a
limit one byte below the formula (must fail before allocating) and at the formula (must
succeed), and measures retained heap on JVM with `ThreadMXBean.getThreadAllocatedBytes` to
check the formula is an upper bound within 25%.

### D2. Time bounds

For each decoder and reader, a list of known algorithmic attacks with a test each, run under a
time budget relative to a linear baseline (input size times a per-format constant measured on
the runner, so the gate is relative, not wall-clock):

- quadratic matching: long runs of length-1 offsets (LZ77 family), overlapping copies;
- table rebuild storms: zstd and brotli tables replaced every block, Huffman trees of maximum
  depth, bzip2 with 6 tables and 18,002 selectors;
- archive structure: ZIP with 65,535 entries pointing at one local header ("zip bomb by
  overlap"), central directories that loop, 7z folder graphs with cycles, ISO directory loops,
  SquashFS inode loops, CAB folder references out of range, RAR VM filter storms, deep TAR
  pax chains;
- nested archives are the caller's job and documented so.

A loop or overlap the reader can detect is rejected (`ArchiveFormatException`); what it cannot
is bounded by the entry count and total-size limits.

### D3. Extraction safety

`extract` in `archivekodec-io` gains, behind `ExtractOptions` with safe defaults:

- **Symbolic link races:** a link is created only after every file under its target path has
  been written, and writing through an existing link inside the destination is refused (open
  with no-follow where the platform has it: `O_NOFOLLOW` on POSIX, `LinkOption.NOFOLLOW_LINKS`
  on JVM, reparse-point checks on Windows).
- **Collisions:** names that collide after case folding (on case-insensitive targets, detected
  by a probe file) or after Unicode NFC/NFD normalisation (macOS) are refused or renamed, by
  option.
- **Windows names:** reserved device names (`CON`, `NUL`, `COM1`...), trailing dots and spaces,
  `:` streams, and characters invalid on NTFS are refused or escaped, on every platform when
  `portableNames = true`.
- **Path length:** components over 255 bytes and paths over the platform maximum are refused
  with the entry's name.
- **Hard links** resolve only to entries already extracted inside the destination.

### D4. Mutation testing

PIT on the JVM targets of the codec modules, run weekly as a report (`docs/mutation.md`). A
module whose score has been stable for four weeks gets a gate at its score minus two points.
Surviving mutants in limit checks are treated as missing tests and fixed.

### D5. OSS-Fuzz

A `projects/archivekodec` integration (Dockerfile, `build.sh` building the Jazzer harnesses
from `fuzz/`, `project.yaml`) prepared in `fuzz/oss-fuzz/`, submitted by the owner, since it
needs a Google account and acceptance of OSS-Fuzz's terms.

### D6. Supply chain

- Build provenance: `actions/attest-build-provenance` on the publish workflow for every jar,
  klib and the npm tarball.
- SBOM: CycloneDX JSON generated from the resolved dependency graph (the library has no
  runtime dependencies beyond the Kotlin stdlib; the SBOM says so) and attached to releases.
- Reproducible builds: CI builds the release artifacts twice in clean checkouts and compares
  hashes; differences fail the job. Jar timestamps and ordering fixed where Amper allows.
- `SECURITY.md` names the supported versions, the private reporting channel (GitHub security
  advisories) and the response times.

### D7. Independent review

A review package in `docs/review.md`: the threat model, the trust boundaries (every reader and
decoder takes hostile input; the caller owns paths and passwords), the limit-enforcement
design, the AES and PBKDF2 ports and their test vectors, and the list of parsers by risk. The
review itself is external; its findings land as issues and are closed here.

## Plan

1. **D1 memory formulas** (M): one module at a time, each with `DecoderMemoryTest` cases;
   codecs first, then archive readers (7z folders, CAB folders, WIM chunks, SquashFS caches).
2. **D2 attack tests** (M): the list above as `TimeBoundTest`, with the relative budget.
3. **D3 extraction safety** (M): options, platform no-follow, collision probes, tests on JVM
   and linuxX64 with real file systems.
4. **D4 PIT** (M): a JVM-only Gradle-free runner (PIT's command line) over the built jars,
   weekly workflow, report page.
5. **D5 OSS-Fuzz files** (S).
6. **D6 supply chain** (S): attestation, SBOM, double build, `SECURITY.md` update.
7. **D7 review package** (S), then the external review.
8. **Close**: 30 nights of fuzzing with no open finding (the job's history is the evidence),
   review findings closed.

## Progress

- Step 1: `ArchiveLimits.checkDecoderMemory(bytes, what)` is the shared check; it throws
  `DecompressionBombException` naming the decoder memory limit (no separate exception kind,
  so callers that catch the bomb exception keep working). A survey of every decoder found
  most already declared their window, dictionary or model; the gaps were LZ4 frame and
  legacy blocks, LZOP blocks, CAB folders in LZX and WIM chunks in XPRESS and LZX, which now
  declare before allocating. A 7z folder decoded whole may hold no more in its coders'
  outputs together than one output may (`maxUncompressedBytes`), since a valid BCJ2 folder
  holds an intermediate about its output's size and could not fit a memory cap of 256 MiB.
  `archivekodec-parallel` holds up to `parallelism` times the limit, as its KDoc says.
  `DecoderMemoryTest` checks each new bound one byte under and at the declared amount;
  bzip2, LZMA, xz, lzip, zstd, brotli, PPMd, Quantum, LZMS and the readers keep their own
  tests. Allocations bounded only by the output limits (whole-array outputs) are out of D1.
- Step 2, first part: a survey of D2's list found the loop and range guards in place (7z
  bindings, ISO, UDF, SquashFS, WIM, HFS+, CAB, XAR depth) and every LZ copy linear in its
  output. The one quadratic case was TAR: each member copied the global pax records, and each
  `g` header the ones before it, so many global keywords or headers made every member slow.
  The global headers may now set 1,024 keywords together (`ArchiveUnsupportedException`
  beyond), on both the random-access and the stream reader.
- Step 2, tests: `StructureLoopTest` (every platform) patches archives from the writers into
  loops and bad references and checks each guard's own error, in under 5 seconds: 7z coder
  and stream counts and shared bind outputs (a cycle cannot be reached once outputs are
  distinct), ISO and UDF directories that point at the root, ISO depth 255, SquashFS and WIM
  loops and depth 1,024, a CAB file naming a missing folder, HFS+ leaf chains that loop and
  folders that are their own ancestors, bzip2 table counts; selectors past 18,002 are read
  and dropped, as libbzip2 does since CVE-2019-12900. It found that SquashFS walked
  directories by recursion and overflowed the JVM's stack at 1,025 levels, before its depth
  check; the walk now keeps its own stack. `TimeBoundTest` (JVM) is the relative budget: CPU
  time, best of three after a warm-up, against the same codec decoding text of the same
  size, at most 20 times: one-byte runs of 32 MiB through DEFLATE, zstd, LZ4, LZMA and xz all
  decode faster than the text, and 65,535 ZIP records sharing one local header list in less
  time than 65,535 real entries.
- Step 3: `extractTo(directory, options)` in `archivekodec-io` writes into a folder through a
  platform layer that never follows a link below it: `openat` with `O_NOFOLLOW` and `O_EXCL`
  on Apple, Linux (through `syscall`, as Kotlin/Native's glibc headers declare no `*at`
  functions) and Android native; `java.nio.file` with `NOFOLLOW_LINKS` and `CREATE_NEW` on the
  JVM and Android 8+; `CREATE_NEW` with reparse points refused on Windows; `lstat` and `wx` on
  Node. Creating every file exclusively makes the file system report case and normalisation
  collisions itself, so no probe file is needed. `ExtractOptions` sets the collision policy
  (fail, skip, rename), `portableNames` and `escapeNames` (`PortableNames` in
  `archivekodec-base`), and `symbolicLinks`, off by default; links are made last, with the
  target `PathGuard.resolveLink` resolves to. Hard links are copies, as in `extract`, so they
  always name data already inside the destination. `ExtractToTest` runs on the JVM and
  linuxX64 against real folders: links in the destination, links in a file's place, each
  collision policy, links out of the folder, a link named like a later folder, Windows names,
  long components and hard links. Not run here: Apple, Windows and Node.
- Step 4: `scripts/mutation.py` runs PIT 1.30.2's command line, its jars pinned by SHA-256,
  over each codec module's compiled classes with the umbrella's JVM tests of the same
  packages, and over `security` (target `limits`). Test classes share their packages, so only
  the module's own output is mutable. The weekly `Mutation` workflow runs one job per target
  and renders `docs/mutation.md`; `scripts/mutation-gates.json` holds no gate yet, as a gate
  needs four stable weeks. The first run found one surviving mutant in a limit check,
  `ExtractionBudget.maxBytes`, whose getter no test read; `ExtractionBudgetTest` now does.
- Step 5: `fuzz/oss-fuzz/` holds `project.yaml`, `Dockerfile` and `build.sh` for
  `projects/archivekodec`. `build.sh` builds through `scripts/fuzz.py classpath` and writes one
  target per entry of `scripts/fuzz.py list`, the nightly workflow's matrix. Submitting it, with
  the contact address filled in, is the owner's step.
- Step 6: `scripts/sbom.py` writes the release's CycloneDX 1.5 SBOM from the module manifests,
  with no timestamp, so a commit always gives the same file. `scripts/reproducible.py` builds
  the published JVM jars twice in clean worktrees and compares them byte for byte. The publish
  workflow runs that check first, writes the SBOM, attests the provenance of every jar, klib,
  module file and POM, and attaches the SBOM to the release. `actions/attest-build-provenance`
  is pinned to `e8998f9` (v2.4.0, the commit the `v2` tag names), as the other actions are.
  `SECURITY.md` names the supported versions, the response times and how to verify a release.
- Step 7: `docs/review.md` is the review package: threat model, trust boundaries, how each
  limit is enforced, the cryptography with its sources and vectors, and the parsers by risk.
  The external review itself is the owner's to commission.
