# Stage 1: measurement and safety net

Spec and implementation plan for the Stage 1 items of #154 that are not module boundaries:
benchmarks for every codec, real corpora, the regression gate and size probes (measurement), and
the differential lane, conformance corpora, fuzzing, runtime coverage and the compliance matrix
(safety net). The Stage 1 bar is that every later stage can be judged by a number or a test in CI.

## Where it is today

- `benchmarks/` is one shared harness (`Benchmarks.kt`) with JVM and Node runners. It times
  DEFLATE, LZ4, Snappy and five checksums, in one direction each except DEFLATE, LZ4 and Snappy,
  on three generated corpora (text, random, runs) at 100 B, 1 KiB and 64 KiB (and 4 MiB in the
  full profile). Decoder inputs are the output of the same revision's encoder.
- `benchmarks/run.py --check` compares MB/s with `baseline.json` and fails below
  `minimum_ratio` 0.1: a 10x gate, which catches only catastrophes.
- No size measurement exists. `DecoderReachabilityTest` checks constant pools, not what a
  shrinker keeps.
- `fuzz/` has Jazzer harnesses (`ArchiveFuzzer`, `CodecFuzzer`) and a nightly job.
- Interop tests run the JDK's and the system's tools where present (`test@jvm/*InteropTest`).
- `docs/formats.md` holds hand-written feature tables.

## Goals

1. Every codec is timed in both directions, at every level it accepts, on JVM, Node, wasmJs and
   linuxX64, with peak allocation where the runtime reports it.
2. Decoder inputs are fixed bytes written by the reference tools, committed with the tool
   versions, so a change to an encoder cannot move a decoder number.
3. A gate near 10% that holds on shared CI runners.
4. Size numbers for four consumers on each packaging route, in CI, on pinned tool versions.
5. Every reader and decoder is cross-checked against the reference tools in both directions, on
   published conformance corpora, and under coverage-guided fuzzing.
6. `docs/formats.md`'s tables come from the tests.

## Non-goals

- Making anything faster. That is Stage 5; this stage only measures.
- A dedicated benchmark machine. The gate must work on hosted runners.

## Design

### M1. Benchmarks for every codec

**Cases.** The harness enumerates `Codecs.REGISTRY.implemented`, so a new codec is timed without
an edit. For each codec it times `decode` on each fixed input and `encode` at each level. Levels
come from a small table per codec (`DeflateOptions` 0 to 9, `Bzip2Options` 1 to 9,
`Lz4Options` fast and the HC levels it has, and so on); a codec with no options has one level.
Operation names are `<codec>.decode` and `<codec>.encode.<level>`. The existing names stay, so
the history of `inflate`, `deflate`, `lz4.*` and `snappy.*` carries over.

**Fixed decoder inputs.** `benchmarks/reference/` holds, for each corpus and size, the bytes
that `gzip -6`, `xz -6`, `zstd -3`, `brotli -q 6`, `lz4 -1`, `bzip2 -9`, `lzip -6`, `lzop`,
`compress` and the Python `snappy` and `zlib` modules write. `benchmarks/reference/make.py`
writes them and records each tool's version in `manifest.json` with a SHA-256 of every file. The
harness refuses to run when a file differs from the manifest. Codecs with no reference tool
(PackBits, PalmDOC, LZW in PDF form) decode the output of the encoder at a pinned revision, also
committed, and say so in the manifest.

**Runtimes.** `benchmarks` gains `wasmJs` (run in Node) and `linuxX64`. `cpuNanos` is
`process.cpuUsage` on Node, the thread CPU clock on the JVM and `clock_gettime(CLOCK_THREAD_CPUTIME_ID)`
on Linux native.

**Peak allocation.** On the JVM, `com.sun.management.ThreadMXBean.getThreadAllocatedBytes`
around one call after warm-up gives the bytes allocated per call. Native and Node report
`null`: neither has a per-call figure worth trusting. The report schema gains
`allocated_bytes_per_call`.

**Size.** Each encode row also reports `output_bytes`, so ratio and speed come from one run.

### M2. Real corpora

- **Canterbury** (the large and the standard set, about 14 MB) is downloaded in CI from the
  canonical site, checked against SHA-256 values committed in `benchmarks/corpora.json`, and
  cached. It is not committed: its files carry their own copyrights, and the corpus is
  distributed for research use.
- **Silesia** stays opt-in (`ARCHIVEKODEC_SILESIA`), as the corpus test is today, and the
  benchmark runner accepts the same directory.
- **Small entries:** a ZIP and a TAR of 10,000 files of 0 to 200 bytes, opened and read whole,
  reported as microseconds per entry.
- **Consumer paths:** zlib decode of PNG IDAT streams (ImageKodec), and PDF `FlateDecode`,
  `LZWDecode` and `RunLengthDecode` streams (KitePDF), from generated inputs with the same
  shapes: rows of filtered scanlines, and PDF content streams.

### M3. Regression gate

Hosted runners differ by up to 2x between machines and by 10 to 20% between runs on one machine.
A fixed 10% threshold on raw MB/s would fail most runs. The gate therefore:

1. Runs a **calibration case** first and last: a fixed pure-Kotlin workload (CRC-32 by the
   table-less bitwise loop over 1 MiB) whose speed tracks the machine, not the library.
   Every result is divided by the calibration result before comparison.
2. Compares **normalized CPU time per call**, the best of five samples, per operation.
3. Fails an operation when it is more than 10% slower than its baseline, and **re-runs only the
   failing operations** once before reporting, so one noisy sample does not fail the build.
4. Also fails when the **geometric mean** over all operations of one platform moves more than
   5%, which catches a small slowdown spread across many codecs.

The baseline is recorded by `run.py --update-baseline` on the CI runner class (ubuntu-24.04,
x86-64) and stores normalized values, so a local run can be compared with it. `minimum_ratio` is
replaced by `max_slowdown` (0.10) and `max_mean_slowdown` (0.05). A pull request that is
expected to be slower updates the baseline in the same change.

### M4. Size probes

`size-probes/` holds four consumer programs, each a few lines over the public API:

| Probe | Uses |
|---|---|
| empty | `ArchiveKodec.VERSION` only |
| zlib | `Zlib.decompress` |
| zip | `ZipReader` over a byte array, reading one stored and one DEFLATE entry |
| full | `ArchiveKodec.open` and one call of every codec |

Each is built four ways, with tool versions pinned in `size-probes/versions.json`:

- **JVM through R8** (`r8.jar` from Google's Maven, `--release`, keeping only `main`), and the
  dex size reported;
- **Kotlin/JS** production build bundled by esbuild with minification, gzip size reported;
- **wasmJs** production build optimized by Binaryen `wasm-opt -Oz`;
- **linuxX64** release executable, stripped.

`size-probes/run.py` writes a table and compares it with `size-probes/baseline.json`; growth over
5% (or 4 KiB, whichever is larger) fails unless the baseline changes in the same pull request.
A plain-JVM check lists the classes that the `zlib` probe's `main` resolves when run with
`-verbose:class`, and fails when one of them is from a package outside `base` and `flate`.

### S1. Live differential lane

A CI job installs zstd, xz, brotli, lz4, bzip2, gzip, 7-Zip, bsdtar, Info-ZIP, cabextract, wimlib,
squashfs-tools and xorriso from the runner's package manager, then runs a JVM test suite tagged
`differential` that:

- **reads** what each tool writes, over a matrix of its options (levels, block sizes, checksums,
  dictionary sizes, solid or not, each SquashFS compressor), on the generated corpora;
- **writes** with ArchiveKodec and checks that the tool reads the result back to the same bytes,
  for every encoder and writer ArchiveKodec has.

The matrix lives in one table per tool, so adding an option is one line. A test whose tool is
missing fails in this job and is skipped elsewhere, so a developer machine without the tools
still passes.

### S2. Conformance corpora

`conformance/` downloads, at pinned commits with SHA-256 checks: xz-utils `tests/files`, zstd's
`tests/` golden files (and `decodecorpus` output from a pinned seed), the brotli test vectors,
libarchive's `libarchive/test/*.uu` archives, Go's `archive/zip/testdata` and Python's
`Lib/test/archivetestdata`. A manifest records each set's license, and only BSD, MIT, Apache,
PSF or public-domain sets are used. Each file has an expected outcome (decodes to these bytes,
or fails with this exception type), kept in the manifest. A JVM test runs them all.

### S3. Coverage-guided fuzzing

- One Jazzer harness per decoder and per reader, generated from `Codecs.REGISTRY` and
  `Formats.REGISTRY`, so new ones are covered without an edit.
- ClusterFuzzLite runs each harness for 5 minutes on every pull request that changes `src`.
- Every crash is minimized and committed under `testResources@jvm/fuzz-regressions/`, and a
  common test (not only JVM) runs each one on every target, expecting an `ArchiveException`.

### S4. Runtime coverage

- JS and wasmJs suites also run in headless Chromium (Playwright), not only Node.
- Android tests run on an emulator (API 21 and the latest) in CI, not only on the host JVM.

### S5. Compliance matrix

Tests that check a format feature carry an annotation, `@Feature("zip", "zip64", Accepted)`
(states: `Accepted`, `Refused`, `Untested` is implied). A JVM test collects the annotations by
reflection, writes `docs/compliance.md`, and fails when the committed file differs. The feature
list per format is a committed table, so a feature with no test shows as untested, not missing.
`docs/formats.md` links to the matrix instead of keeping its own tables.

## Implementation plan

Each step is a commit with the suites green.

1. **Every codec in the harness (M1).** Enumerate the registry, level tables, `output_bytes`,
   JVM allocation, new report schema 2; `run.py` validates schema 2.
2. **Reference inputs (M1).** `benchmarks/reference/make.py` and the committed files and
   manifest; the harness decodes them.
3. **Gate (M3).** Calibration, normalized times, re-run, geometric mean, new baseline fields.
4. **wasmJs and linuxX64 runners (M1).**
5. **Corpora (M2).** Canterbury download and cache, small-entry and consumer-path cases.
6. **Size probes (M4).**
7. **Conformance corpora (S2)**, then the **differential lane (S1)**.
8. **Compliance matrix (S5).**
9. **Fuzzing (S3)** and **runtime coverage (S4)**: CI configuration that can only be proven on
   CI, so these come last and are verified on the first run.

## Steps 1 to 3 as built

- **Names.** The old names did not carry over: `inflate` became `deflate.decode`, `deflate`
  became `deflate.encode.6`, `jdk.inflate` became `jdk.deflate.decode`, and so on, so every
  operation follows one pattern. The schema moved to 2 and the baseline was recorded again.
- **Levels.** All levels of every codec would take hours; the table times DEFLATE, zlib and gzip
  at 1, 6 and 9, bzip2 at 1 and 9 (on 64 KiB both use one block), and the rest at their default.
  Deflate64 takes no options. The smoke run takes about 12 minutes; warm-up stops at ten times
  its minimum time, as bzip2 and PPMd on 100 bytes otherwise spent 15 seconds each reaching
  20,000 calls.
- **Reference inputs.** Only the 64 KiB text and run corpora have them (24 files, 248 KB);
  random input is incompressible and says little about a decoder. There is no packaged
  Snappy tool, so Snappy decodes its own output, as do Deflate64, LZMA2, PPMd, LZW, PackBits
  and PalmDoc; the manifest names each with its reason, and the runner fails on a codec that
  has neither a reference file nor a reason. `run.py` checks every file's SHA-256 before
  running. The core's own output is regenerated each run rather than pinned: a change to an
  encoder then moves its decode time too, which the gate reports.
- **Gate limits.** 10% per operation and 5% on the mean did not hold. Two identical runs on a
  shared four-CPU cloud worker had 391 of 1,047 operations more than 10% apart. Over two pairs of
  runs, after one re-run, single operations still varied up to 1.9x on the JVM, 1.6x native and
  2.2x on Kotlin/Wasm; Kotlin/JS inputs of 1 KiB and less were bimodal, 0.2x to 5x, as V8 tiers
  code differently per process; each platform's geometric mean stayed within 9%. The limits are
  therefore 2.5x per operation (Kotlin/JS from 64 KiB only) and 15% on each platform's mean:
  four times tighter than the 10x gate it replaces. The per-operation 10% needs the stable runner
  of the first risk below.
- **Platforms (step 4).** `benchmarks-wasm` (`wasm-js/app`, run in Node) and `benchmarks-native`
  (`linux/app`, linuxX64 only) read the clock through `process.cpuUsage` and
  `clock_gettime(CLOCK_THREAD_CPUTIME_ID)`. CI runs one job per platform, about 12 minutes each,
  and compares it with that platform's part of the baseline (`--platforms`).
- **Baseline machine.** The baseline was recorded on the development worker, not on
  `ubuntu-24.04`. Calibration removes overall speed; if CI fails without a code change, its
  `benchmark-results` artifact becomes the baseline.
- **Corpora (step 5).** `--suite corpora` reads the Canterbury files the tests already commit,
  so only the large set is downloaded (full profile). It reports, with no baseline: real files are
  where ratio and speed matter, but their timing noise is no better than the synthetic corpora's,
  and the smoke gate already covers every codec. Small entries report `us_per_entry`. The consumer
  streams are generated in the harness rather than taken from ImageKodec and KitePDF, so the suite
  needs neither project.
- **Conformance (step 7, S2).** Release tarballs, not repository checkouts, pin each set, as
  their hosts are the ones CI reaches; `fetch.py` checks each SHA-256. Expected outcomes come from
  the reference tools rather than from each project's own test expectations, which live in code
  (Go, CPython, libarchive) rather than data. zstd is the exception: its folders say which files
  must fail, and the packaged zstd 1.5.5 predates three of its 1.5.6 files, so the `zstandard`
  module decodes the rest. The test is a ratchet over `status.tsv`, which lists the 96 of 505 files
  that differ with a reason each; the first run found one bug (ZIP directories marked only by
  attribute), fixed with it. The rest are features (LHA, RPM, mtree, 7z BCJ2 and zstd, multi-volume
  RAR, zisofs), Stage 2's layer removal, name-charset choices, and eight cases to investigate.
- **Size probes (step 6, M4).** One library module, `size-probes/probes`, holds the four probe
  functions, and sixteen app modules (`<probe>-<platform>`) each call one from `main`: an app
  has one main and one platform, and whole-program shrinking then keeps only what that probe
  reaches. R8 runs over the jars of each JVM app's executable jar, against the Android SDK's
  `android.jar` (CI's lanes already install it), with `--min-api 26`. The probe inputs are hex
  strings, so no probe pulls in the standard library's Base64. The zlib probe loads classes
  from `archivekodec-base` and `archivekodec-flate` only, so the split of Stage 1 step 5 holds
  for its first consumer. The first baseline is in `size-probes/README.md`: zlib costs 23 KB of
  dex, 14 KB of gzipped JS and 34 KB of wasm; the full library 492 KB, 261 KB and 649 KB.
- **Differential lane (step 7, S1).** `DifferentialTest` (JVM, opt-in by
  `ARCHIVEKODEC_DIFFERENTIAL=1`) holds one table row per tool invocation: ten stream tools
  (gzip, bzip2, xz, `.lzma`, lzip, zstd, brotli, lz4, lzop, compress) over five inputs, both ways,
  and 7-Zip, Info-ZIP, bsdtar's formats, GNU tar and cpio, mksquashfs per compressor, wimlib,
  xorriso and gcab writing a tree that ArchiveKodec lists and reads; GNU tar, cpio, unzip, 7-Zip, ar
  and bsdtar extract what the tar, cpio, ZIP and ar writers write. gcab stands in for cabextract,
  which only reads. A row may carry a known gap; like the conformance ratchet it must keep failing,
  so a fix forces the mark off. The first run found one bug, an empty ISO 9660 file whose extent
  lies past the image (as bsdtar writes it) refused as out of range, fixed with it. The known gaps
  are LZMS (two WIM rows) and nine-bit `compress` streams, which the decoder refuses on purpose:
  ncompress's width change at a full nine-bit table matches neither reading tried, so it waits for
  a pinned reference.
- **Findings.** On Node, zstd decodes 40 times and PPMd 9 times slower than on the JVM; on
  the JVM bzip2 allocates 3.8 MB to decode 64 KiB. These are Stage 4 leads.

## Steps 8 and 9: detailed design and plan

### Compliance matrix (S5)

- `Feature(format, feature, support)` is a repeatable runtime annotation in common test code;
  `Support` is `Accepted` or `Refused`. The feature table is
  `archivekodec/testResources@jvm/compliance/features.tsv`: format, feature id, description.
- `ComplianceMatrixTest` (JVM) walks the compiled test classes, collects the marks, and fails
  on a mark the table does not list, or a feature marked both accepted and refused. It renders
  `docs/compliance.md`, a summary row per format and a table per format, and fails when the
  committed file differs; `ARCHIVEKODEC_COMPLIANCE_WRITE=1` writes it.
- `docs/formats.md` keeps its capability tables, which say *how much* of each codec is there
  (levels, options), and links the matrix for *what is tested*. One table cannot say both
  without becoming unreadable.

### Fuzzing (S3)

- **Targets from the registries.** `fuzz/src/Targets.java` prints every decoder id of
  `Codecs.REGISTRY` and every format id of `Formats.REGISTRY`; `scripts/fuzz.py --list` prints
  them as a JSON matrix. `CodecFuzzer` takes a decoder by id, so decode-only codecs (HUFF/CDIC)
  are covered. The nightly workflow builds its matrix from `--list`, so a new codec or format
  is fuzzed without a workflow edit.
- **Pull requests.** A `fuzz-pr` workflow runs on pull requests that change library sources:
  it lists the targets, then fuzzes each for 5 minutes in a matrix job, seeded from the test
  resources and the nightly corpus cache. ClusterFuzzLite, as first planned, builds harnesses
  inside OSS-Fuzz's Docker images; this project's Kotlin Toolchain build and pinned Jazzer
  already run on the runner, so the same harnesses run there without a second build system.
  The difference is reporting: findings are job artifacts, not ClusterFuzzLite's SARIF.
- **Regressions.** A finding, once fixed, goes to
  `archivekodec/testResources@jvm/fuzz-regressions/<target>/<name>`. `scripts/fuzz.py
  regressions` embeds every file into `archivekodec/test/.../FuzzRegressions.kt` (hex), which a
  common test runs on every platform: each input must return within the limits or throw an
  `ArchiveException`. A JVM test fails when the generated file is out of date; the generator is
  that JVM test (`ARCHIVEKODEC_FUZZ_REGRESSIONS_WRITE=1`), not the script, so there is one
  implementation. The folder starts empty: a first pass of 4 minutes over detection and 45
  seconds over each of zstd, brotli, xz, LZ4, bzip2, PPMd and LZW found nothing. Building
  `--list` also showed the fuzz script compiled against the core jar alone, which the module
  split of Stage 1 step 5 had left without base, flate, archive-api and unix: fixed.

### Runtime coverage (S4)

- **Browsers.** `integration-tests/web-tests/run.py --browser` links the core's JS and wasmJs
  tests and runs each in headless Chromium through Playwright: `browser.mjs` opens
  `browser.html` over a local HTTP server, which defines Mocha-style `describe`/`it` so that
  kotlin-test on both Kotlin/JS and Kotlin/Wasm registers its tests there, then runs them one by
  one and reports a count. The toolchain's own wasmJs runner also uses Chromium, but gives a
  module 30 seconds in all, which the core's 1,078 tests do not finish in; this one has no such
  cap. A `browsers` CI job installs Playwright 1.63.0 and its Chromium.
- **Android.** The core's Android unit tests run on the host JVM. `integration-tests/
  android-device/run.py` runs the common tests on Android's runtime instead: it takes them as
  the JVM build compiles them, dexes them with the library, kotlin-test and the JUnit 5
  annotations for API 21 with D8 (from the R8 jar the size probes pin), pushes them, and runs
  `Runner.java` with `dalvikvm`, a reflective runner that finds the JUnit 5 annotations by name.
  Instrumented tests would need an APK and the Android Gradle plugin, which this build does not
  use. `emulator.sh` starts an emulator with the SDK's own tools (no third-party action), and an
  `android-device` CI job runs API 21 and the newest image. `--host` runs the same classes on
  the local JVM, which is how the runner was checked: 1,078 passed. The emulator itself needs
  KVM, so its first proof is CI's first run.

### Plan

1. Compliance matrix: annotation, table, generator test, marks across the suite, docs.
2. Fuzz targets from the registries, nightly matrix from `--list`, `fuzz-pr` workflow.
3. Regression corpus, generator, common test.
4. Browser test runner and CI job.
5. Android emulator CI job.

## Risks

- **Runner noise beats the calibration.** If the re-run still flakes, the gate moves to a
  self-hosted runner, as #154 allows ("a stable runner"), and the normalized baseline carries over.
- **Download hosts.** Canterbury and the conformance sets come from outside GitHub. Each is
  cached in CI by its SHA-256, so an outage fails only a cold cache.
- **Tool drift in the differential lane.** Package versions change under the runner image; the
  job prints every tool version first, so a new failure can be traced to a tool update.
