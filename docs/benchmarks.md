# Benchmarks

The `benchmarks` module runs the same Kotlin corpus generator, codec calls and
checksum calls on the JVM, Kotlin/JS and Kotlin/Wasm (both in Node), and Kotlin/Native linuxX64. It is a development tool and is not
published with the libraries. It has no dependency beyond the core and Kotlin
standard library.

Run from the repository root, with the Android SDK that the build needs in
`ANDROID_HOME`. The Kotlin Toolchain downloads the JDK. The runner uses `node` from
`PATH`, or else the Node that the toolchain downloaded.

```sh
# Short run, including a comparison with the committed baseline.
python3 benchmarks/run.py --check

# Longer warm-up, more samples, and 4 MiB cases.
python3 benchmarks/run.py --profile full --output benchmarks/build/full.json

# Tests for the comparison gate, including an intentional slowdown.
python3 -B -m unittest discover -s benchmarks -p 'test_*.py'
```

Avoid running other builds or benchmarks at the same time. Results are saved to `benchmarks/build/results.json`
unless `--output` is supplied. Each result includes every measured sample,
iterations, input size and CRC-32, and throughput in decimal MB/s of input bytes.
The report also records the runtime versions, source revision, working-tree state
and operating system. Compare several runs before drawing performance conclusions.
The runner finishes compilation first, then runs the platforms one after the other,
so no compilation overlaps a measurement run. `--platforms jvm,js` limits a run to some of
them. The `benchmarks-jvm`, `benchmarks-js`, `benchmarks-wasm` and `benchmarks-native` apps
hold the entry points.

## Streams and archives

`python3 benchmarks/run.py --suite streams` measures work that the baseline run leaves out:

- Each codec from an array to an array, from a source to a sink, and through an encoder session.
- zstd with a window of 128 MiB, decoded from a source.
- Reads of whole archives with PPMd, LZX, LZMS, LHA, RAR, 7z AES and ZIP AES.
- ZIP and TAR archives of 10,000 files of 100 bytes, or 100,000 with `--profile full`.

`--check` compares each operation with `benchmarks/stream-limits.json`. That file holds times divided by
the calibration loop, so they compare across machines, and the limit is 3 times. An operation over
it is timed once more before the check fails. The check also fails when an encoder session writes over
2 percent more than the array call at the same level. brotli runs at quality 1 and the LZMA family at
level 3 here, the levels of a session without options. `--record-baseline` replaces the
costs of the platforms that ran. Kotlin/Native has no recorded costs.

## Workloads and timing

The versioned corpora use a fixed xorshift32 seed of 42, implemented in common
Kotlin with 32-bit arithmetic. They include a small ASCII word dictionary, random
bytes, repeated `A` bytes, and random bytes explicitly wrapped in RFC 1951 stored
blocks. Smoke runs use 100 B, 1 KiB and 64 KiB inputs. Full runs add 4 MiB inputs.

Every text, random and run input measures CRC-32, CRC-32C, Adler-32, CRC-64 and xxHash32,
and every codec of the umbrella registry, `Codecs.REGISTRY`, except STORE: a new codec is
measured without an edit to the harness. Each codec has a `<codec>.decode` case and one
`<codec>.encode.<level>` case per level the harness's level table names for it: DEFLATE, zlib
and gzip at levels 1, 6 and 9, bzip2 at 1 and 9, and every other codec at `default`. Decoders
read the core encoder's output. Stored-block cases measure `deflate.decode` only.

The 64 KiB text and run inputs are also decoded from streams the reference tools wrote, as
`<codec>.decode.reference`, so a decoder is not timed only on its own encoder's choices.
`benchmarks/reference/make.py` rebuilds the corpora in Python and runs gzip, bzip2, xz (also
for `.lzma`), lzip, zstd, brotli, lz4, lzop, ncompress, lzfse and Python's zlib (raw DEFLATE and zlib).
`benchmarks/reference/manifest.json` records each file's SHA-256, command and tool version, and
names the codecs no tool writes a bare stream for, with the reason. The runner fails when a codec
has neither. Run `make.py` again only when a corpus or a tool changes, and commit its output.

Each result also records `output_bytes`, the size of the returned array (null for checksums),
and on the JVM `allocated_bytes_per_call`, the bytes the measuring thread allocated per call
over the timed samples (null on Node, which cannot tell). Decoder inputs are made once
before timing. Corpus creation, checksum comparisons and round-trip checks are outside
measurement. Decoding uses no compression-ratio limit, since the run corpus is beyond 10,000:1.

JVM results include JDK `CRC32`, `CRC32C`, `Adler32`, raw `Inflater`, and raw
`Deflater` at levels 1 and 6. Both inflaters read exactly the same compressed bytes.
The JDK inflater reference allocates the known output size; the core grows its
output buffer. Encoding measurements include fresh encoder instances, output
allocation, and conversion to the returned byte array. The core encoder runs at its
default level 6, and the JDK levels are references, not identical parsing algorithms.
The JDK checksums are checked against the core before timing.

The harness uses current-thread CPU time on JVM and `process.cpuUsage()` (user plus
system CPU time) on Node. Node's measure covers the process, including runtime
helper threads; JVM's excludes helper and GC threads. These clocks avoid charging
time while the process is descheduled, but do not make JVM/Node numbers directly
comparable. This small custom harness uses CPU timers rather than the wall-clock
timers of a general benchmark framework.

Each case has an adaptive warm-up of at least 100 ms of CPU time in smoke mode, or
250 ms in full mode. A minimum call count also warms tiny inputs past JIT
invocation thresholds: 4 MiB divided by input size, clamped to 8–20,000 calls.
Both conditions must be satisfied, unless warm-up has already taken ten times its minimum time:
a case that slow per call, such as bzip2 on 100 bytes, which sets up 900 kB blocks, has had its
loops compiled long before. The actual warm-up is saved with each result.
Batches target 50 ms or 100 ms respectively, with between one
and 1,048,576 calls per batch. The reported rate uses the fastest of three smoke
samples or five full samples. A JVM volatile sink and a Node global sink retain
results to prevent dead-code elimination. Sink and call overhead is included,
which matters most for tiny inputs and hardware-accelerated JDK checksums.

## Corpora

```sh
python3 benchmarks/run.py --suite corpora
```

The corpora suite has no baseline and runs on the JVM and Kotlin/JS by default (`--platforms`
selects others). It saves its report to `benchmarks/build/corpora.json` and prints a summary.

- **Real files.** Each file of the Canterbury corpus, the copy the tests commit, decoded and encoded
  by every codec at its default level, as `file/<name>`. The full profile adds the large set
  (E.coli, bible.txt, world192.txt), downloaded once into `benchmarks/build/corpora` and checked
  against its SHA-256 in `benchmarks/corpora.json`. `ARCHIVEKODEC_SILESIA`, a directory of Silesia
  Corpus files as for the corpus tests, adds those too.
- **Small entries.** A ZIP and a TAR of 10,000 entries of 0 to 200 bytes, written and read whole.
  These rows also report `us_per_entry`: the per-entry cost is what an archive of many small files
  pays, more than throughput.
- **Consumer streams.** What two consumers decode, generated with the same shapes: the zlib stream
  of a 512x512 RGB PNG's filtered scanlines, and a PDF page's content stream through FlateDecode and
  LZWDecode, and a 1-bit scanned page through RunLengthDecode.

On the development worker of the smoke baseline, the JVM read the 10,000-entry ZIP in 2.9 µs per
entry and wrote it in 29 µs per entry (deflating each entry); TAR took 0.9 and 1.5 µs. Kotlin/JS
took 39 and 140 µs for ZIP and 14 and 16 µs for TAR. The PNG scanlines inflated at 121 MB/s on
the JVM and 29 MB/s on Kotlin/JS.

## Compression ratios

Compressed sizes do not depend on speed, so they have their own harness:
`scripts/compression-ratios.py` measures every encoder on the Silesia Corpus next to the
reference tools, and `--memory` finds the heap each codec needs.
[Compression ratios](compression.md#compression-ratios) and [Memory](compression.md#memory)
show the results and how to reproduce them.

With `--corpus canterbury --check` it runs on the committed Canterbury Corpus in a few minutes
and fails when an encoder's size, relative to its reference tool's, is above the
`allowed` ratio in `benchmarks/ratio-targets.json`; the CI differential lane runs it. `goal` is
the ratio each encoder aims for. `--write-targets` records a run's ratios, which an encoder
change that improves a ratio does in the same commit, so the gate holds the gain. On Silesia,
`--check` and `--write-targets` use `benchmarks/ratio-targets-silesia.json` instead; CI does not
run it, since the corpus takes hours.

## Encryption

```sh
python3 benchmarks/run.py --suite crypto
```

The crypto suite measures `BuiltInCryptoProvider` on random data, then `KotlinCryptoProvider`
(the `kotlin.` cases), which on the JVM is a different path:

- AES-128 and AES-256 in ECB mode, AES-256 CBC decryption, HMAC-SHA1 and HMAC-SHA256, and the write and read
  of one stored WinZip AES-256 entry, in MB/s of input.
- The PBKDF2 of one WinZip AES-256 entry and of one RAR 5 key, and the opening of a 7z AES archive that 7-Zip wrote
  with 2^19 key rounds, in milliseconds per call.

On the JVM it adds the JDK's AES-256 and HMAC-SHA1 as references. The suite has no baseline,
and CI does not run it. It saves its report to `benchmarks/build/crypto.json`, and
[Encrypted archives](encryption.md#speed) shows the latest numbers.

## Baseline and CI

`benchmarks/baseline.json` contains all measurements from the documented smoke
baseline. CI runs one benchmark job per platform; each requires every expected case and
the same operations as its part of the baseline, and checks corpus identities.

Times are compared after calibration. Before and after the suite, each runtime times a
bitwise CRC-32 over 1 MiB with no table, which measures the machine and not the library.
Every time is divided by the mean of those two, in the report and in the baseline, so a
slower or faster runner cancels out. The gate then fails when:

- an operation's best times, in their geometric mean over its inputs (each sample and size), are
  more than 2.5 times the baseline's (`max_slowdown`, per platform; on Kotlin/JS only inputs of
  64 KiB count, `per_operation_min_bytes`),
- any single input of an operation is more than 10 times the baseline's
  (`max_single_slowdown`), or
- a platform's geometric mean over all its operations is more than 15% slower
  (`max_mean_slowdown`).

Shared runners stall now and then, so before failing, the runner times the failing operations
once more, with fresh calibration, and keeps the faster run of each; a re-run result is marked
`"rerun": true`. [Smoke baseline](#smoke-baseline) explains how the limits were chosen.
They may still flag noise on a busy runner: read the report before treating a failure as a regression. They are
not an API throughput guarantee.

To replace the baseline after an intentional change:

```sh
python3 benchmarks/run.py --record-baseline
```

Review the JSON diff, repeat the run with `--check`, and update this page with the
machine, runtimes and representative numbers. CI never updates the baseline.
Changing corpus generation also requires increasing `corpus_version` in both the
Kotlin harness and Python validator.

### Smoke baseline

Recorded on 2026-12-18, after the Stage 4 defaults (`compress` without options at each reference
tool's default level), on a shared Linux x86_64 cloud worker reporting an Intel Xeon
processor at 2.30 GHz, with four CPUs available to the process. Runtimes were OpenJDK
21.0.13, Node 22.23.5 (V8 12.4.254.21) for Kotlin/JS and Kotlin/Wasm, and Kotlin/Native
linuxX64, using Kotlin 2.5.0. Compilation finished before the separately executed runs. A smoke
run takes about 12 minutes per platform. CI runs one job per platform on `ubuntu-24.04`, a
different machine: the calibration removes its overall speed, but not every difference between
processors, so replace this baseline with the reports of a CI run (the `benchmark-results-*`
artifacts) if CI fails without a code change.

That happened on 2026-12-19: the first CI run on `main` after the Stage 5 to 9 work measured
Kotlin/Wasm 15.5% slower than this worker in its geometric mean, against a limit of 15%, with
checksums up to 1.8 times slower relative to the calibration and no change to their code. The
JVM, Kotlin/JS and Kotlin/Wasm parts of the baseline are now that run's reports, at 89416c0 on
`ubuntu-24.04` runners; the Kotlin/Native part is still this worker's, since that run could not
build it. The numbers below are this worker's.

Two more CI runs that day, with no change to any codec, still failed single operations: the JDK's
own `jdk.deflate.decode` at 3.1 times on the JVM and `deflate64.decode` at 2.8 times on Kotlin/JS.
Across the three runs one operation varied up to 4.5 times after calibration (Kotlin/JS
`bzip2.decode` of 100 bytes), and a whole run's geometric mean up to 1.5 times on the JVM: shared
runners differ in processor, and the calibration loop does not scale every operation alike. So
each JVM, Kotlin/JS and Kotlin/Wasm operation of the baseline is now the slowest of those three
runs (89416c0, 55c09cb and 7f8719e), expressed in the first run's calibration, and the limits are
unchanged. The gate on CI catches an operation 2.5 times slower than any runner has measured, and a
platform 15% slower in its mean than the slowest runner; finer comparisons need a dedicated machine.

A fourth run then measured the JVM's CRC-32 4 times slower, and the JDK's own `jdk.crc32` just as
slow: on the JVM, `crc32`, `adler32` and `crc32c` hand off to `java.util.zip`, whose speed is the
CPU's CRC instructions, which the calibration loop does not measure. So the gate holds those three
to their JDK reference in the same run (within the 2.5x limit), which fails if the hand-off is
lost, and leaves them and the `jdk.*` references out of the baseline comparison and the mean.

A fifth run, again with no codec changed, measured Kotlin/JS `lzx.decode` of the 64 KiB runs
sample at 3 times the baseline, and 4.4 times in its re-run, while the platform's geometric mean
was 6% faster than the baseline. Across the runs that one case took 137, 137, 274 and 842 µs: V8
compiles it differently from one process to the next. A codec that really gets slower is slower on
all its inputs, so the gate now judges each operation by its geometric mean over its inputs, with
the same 2.5x limit, and a single input fails on its own only beyond 10 times, which still catches
a slow path that only one input reaches. All twelve CI reports so far pass; their slowest
operation is 1.86 times its baseline in its mean.

The limits come from two pairs of identical runs on this worker. After one re-run, single
operations still varied up to 1.9 times on the JVM, 1.6 times native and 2.2 times on Kotlin/Wasm.
Kotlin/JS cases of 1 KiB and less were bimodal, from 0.2 to 5 times, as V8 tiers code differently
from one process to the next; its 64 KiB cases varied up to 2 times. Each platform's geometric
mean stayed within 9%. So an operation fails beyond 2.5 times its baseline time (on Kotlin/JS only
from 64 KiB; its smaller cases count only in the mean), and a platform fails when its geometric
mean is more than 15% slower. That is four times tighter per operation than the 10x gate before
it, and the mean catches a broad slowdown of a few percent per operation. Tighter limits need a
quiet, dedicated machine.

Representative **64 KiB text** results, in decimal MB/s of input. `.decode.reference` reads a
reference tool's stream. These are short smoke measurements on a shared machine, not
sustained-throughput claims; the full profile is preferable for optimization work. All 2,325
measurements, including the other corpora and small inputs, are in the
[baseline JSON](https://github.com/yuroyami/ArchiveKodec/blob/main/benchmarks/baseline.json).
Outliers for later speed work: zstd and PPMd decoding are 15 and 5 times slower on Kotlin/JS than
on the JVM, and Kotlin/Wasm decodes zstd nine times faster than Kotlin/JS.

| Operation | JVM | Kotlin/JS | Kotlin/Wasm | linuxX64 | JVM bytes allocated per call | Output bytes |
|---|---:|---:|---:|---:|---:|---:|
| `adler32` | 26,380.3 | 1,604.7 | 1,272.2 | 1,760.5 | 40 |  |
| `brotli.decode` | 465.7 | 30.3 | 149.2 | 301.7 | 174,264 | 65,536 |
| `brotli.decode.reference` | 467.9 | 30.0 | 150.8 | 301.9 | 174,264 | 65,536 |
| `brotli.encode.default` | 0.5 | 0.0 | 0.2 | 0.5 | 8,995,234 | 11,200 |
| `bzip2.decode` | 54.2 | 20.6 | 17.8 | 33.6 | 3,805,166 | 65,536 |
| `bzip2.decode.reference` | 54.5 | 20.2 | 17.4 | 35.2 | 3,805,161 | 65,536 |
| `bzip2.encode.1` | 14.3 | 7.4 | 2.1 | 12.7 | 1,981,531 | 8,058 |
| `bzip2.encode.9` | 14.1 | 7.6 | 1.9 | 12.2 | 2,781,531 | 8,058 |
| `compress.decode` | 75.4 | 35.9 | 39.9 | 116.6 | 726,664 | 65,536 |
| `compress.decode.reference` | 75.8 | 35.0 | 40.6 | 117.1 | 726,664 | 65,536 |
| `compress.encode.default` | 25.5 | 17.1 | 17.3 | 20.5 | 2,094,898 | 15,153 |
| `crc32` | 72,706.4 | 963.6 | 312.9 | 1,311.4 | 24 |  |
| `crc32c` | 72,464.5 | 973.1 | 313.9 | 1,315.5 | 24 |  |
| `crc64` | 654.0 | 524.8 | 107.5 | 868.6 | 48 |  |
| `deflate.decode` | 554.6 | 159.9 | 204.8 | 321.0 | 259,552 | 65,536 |
| `deflate.decode.reference` | 546.6 | 165.5 | 205.8 | 325.6 | 259,576 | 65,536 |
| `deflate.encode.1` | 70.9 | 33.4 | 23.0 | 52.8 | 452,296 | 16,205 |
| `deflate.encode.6` | 16.1 | 11.2 | 7.8 | 15.6 | 449,235 | 12,118 |
| `deflate.encode.9` | 8.3 | 5.9 | 4.2 | 8.2 | 449,142 | 12,046 |
| `deflate64.decode` | 597.2 | 168.3 | 203.4 | 323.1 | 259,864 | 65,536 |
| `deflate64.encode.default` | 16.0 | 10.9 | 7.7 | 15.3 | 580,379 | 12,138 |
| `gzip.decode` | 647.5 | 141.3 | 124.6 | 236.8 | 162,792 | 65,536 |
| `gzip.decode.reference` | 641.7 | 141.9 | 125.3 | 252.9 | 162,816 | 65,536 |
| `gzip.encode.1` | 71.7 | 31.7 | 21.0 | 49.3 | 468,760 | 16,223 |
| `gzip.encode.6` | 16.0 | 11.3 | 7.5 | 15.3 | 461,611 | 12,136 |
| `gzip.encode.9` | 8.5 | 6.0 | 4.2 | 8.2 | 461,446 | 12,064 |
| `lz4.decode` | 1,025.9 | 125.1 | 229.3 | 456.3 | 131,264 | 65,536 |
| `lz4.decode.reference` | 820.1 | 118.5 | 157.1 | 382.8 | 131,344 | 65,536 |
| `lz4.encode.default` | 272.6 | 96.9 | 73.4 | 173.1 | 386,752 | 29,444 |
| `lzip.decode` | 98.3 | 33.9 | 47.4 | 73.0 | 313,720 | 65,536 |
| `lzip.decode.reference` | 98.3 | 33.9 | 47.3 | 74.0 | 313,728 | 65,536 |
| `lzip.encode.default` | 2.9 | 1.6 | 0.9 | 2.7 | 1,295,702 | 11,171 |
| `lzma.decode` | 102.7 | 34.5 | 57.7 | 81.1 | 147,520 | 65,536 |
| `lzma.decode.reference` | 103.0 | 35.7 | 57.8 | 81.0 | 147,520 | 65,536 |
| `lzma.encode.default` | 2.8 | 1.7 | 0.9 | 2.7 | 1,295,646 | 11,153 |
| `lzma2.decode` | 101.8 | 34.8 | 57.3 | 81.3 | 147,520 | 65,536 |
| `lzma2.encode.default` | 2.8 | 1.6 | 0.9 | 2.7 | 1,372,454 | 11,147 |
| `lznt1.decode` | 838.5 | 103.2 | 278.6 | 471.1 | 200,768 | 65,536 |
| `lznt1.encode.default` | 56.2 | 34.8 | 19.4 | 46.7 | 88,913 | 18,405 |
| `lzo1x.decode` | 544.8 | 72.3 | 166.4 | 240.0 | 200,760 | 65,536 |
| `lzo1x.encode.default` | 299.9 | 192.4 | 108.9 | 220.5 | 121,040 | 22,622 |
| `lzop.decode` | 394.2 | 110.5 | 188.0 | 240.8 | 287,776 | 65,536 |
| `lzop.decode.reference` | 397.2 | 106.8 | 189.4 | 244.1 | 287,056 | 65,536 |
| `lzop.encode.default` | 251.9 | 163.9 | 100.6 | 187.1 | 242,272 | 22,676 |
| `lzw.decode` | 256.5 | 123.4 | 90.2 | 212.4 | 252,176 | 65,536 |
| `lzw.encode.default` | 143.4 | 100.6 | 85.9 | 117.0 | 114,712 | 16,166 |
| `lzx.decode` | 165.6 | 41.4 | 59.3 | 108.7 | 2,483,952 | 65,536 |
| `lzx.encode.default` | 2.3 | 1.7 | 0.9 | 2.0 | 13,735,853 | 11,794 |
| `packbits.decode` | 2,877.5 | 1,035.0 | 994.9 | 2,659.6 | 197,720 | 65,536 |
| `packbits.encode.default` | 1,151.5 | 524.7 | 337.0 | 783.6 | 132,136 | 66,048 |
| `palmdoc.decode` | 800.8 | 105.0 | 304.7 | 403.4 | 171,824 | 65,536 |
| `palmdoc.encode.default` | 61.0 | 51.8 | 14.1 | 51.1 | 370,064 | 17,693 |
| `ppmd.decode` | 20.5 | 3.8 | 4.2 | 17.3 | 1,198,194 | 65,536 |
| `ppmd.encode.default` | 23.7 | 4.6 | 4.3 | 17.9 | 1,096,410 | 7,349 |
| `snappy-framed.decode` | 685.7 | 111.8 | 142.8 | 409.5 | 217,392 | 65,536 |
| `snappy-framed.encode.default` | 250.3 | 132.1 | 62.2 | 165.6 | 303,672 | 20,668 |
| `snappy.decode` | 903.6 | 148.2 | 285.0 | 667.6 | 65,552 | 65,536 |
| `snappy.encode.default` | 273.9 | 156.4 | 77.8 | 204.2 | 151,816 | 20,650 |
| `xpress-huffman.decode` | 577.7 | 109.2 | 181.8 | 325.2 | 330,112 | 65,536 |
| `xpress-huffman.encode.default` | 26.0 | 15.5 | 9.1 | 20.4 | 4,584,362 | 12,981 |
| `xxhash32` | 4,542.3 | 1,879.9 | 426.6 | 2,415.5 | 24 |  |
| `xz.decode` | 88.6 | 32.1 | 38.2 | 73.4 | 147,856 | 65,536 |
| `xz.decode.reference` | 88.0 | 32.5 | 37.1 | 73.1 | 147,856 | 65,536 |
| `xz.encode.default` | 2.8 | 1.6 | 0.9 | 2.7 | 1,373,174 | 11,204 |
| `zlib.decode` | 540.0 | 153.8 | 174.6 | 274.4 | 259,696 | 65,536 |
| `zlib.decode.reference` | 532.5 | 152.9 | 173.7 | 273.5 | 259,728 | 65,536 |
| `zlib.encode.1` | 70.2 | 32.1 | 22.9 | 50.1 | 501,376 | 16,211 |
| `zlib.encode.6` | 16.1 | 11.2 | 7.7 | 15.4 | 494,227 | 12,124 |
| `zlib.encode.9` | 8.3 | 6.0 | 4.2 | 8.2 | 494,062 | 12,052 |
| `zstd.decode` | 141.1 | 9.2 | 84.3 | 231.9 | 151,848 | 65,536 |
| `zstd.decode.reference` | 243.4 | 9.1 | 84.9 | 227.0 | 152,008 | 65,536 |
| `zstd.encode.default` | 90.9 | 8.5 | 22.2 | 70.6 | 839,144 | 13,944 |

| JDK reference | JVM |
|---|---:|
| `jdk.adler32` | 26,563.8 |
| `jdk.crc32` | 76,289.9 |
| `jdk.crc32c` | 74,834.7 |
| `jdk.deflate.decode` | 713.6 |
| `jdk.deflate.encode.1` | 180.9 |
| `jdk.deflate.encode.6` | 34.8 |

## Binary size

`size-probes/` measures what a consumer pays in size: four programs (`ArchiveKodec.VERSION`
alone, one zlib stream, one ZIP, and everything) built for the JVM through R8, for Kotlin/JS
through esbuild, for wasmJs through `wasm-opt -Oz`, and for linuxX64, in bytes:

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| empty | 844 | 2,062 | 15,012 | 381,800 |
| zlib | 23,488 | 14,174 | 33,891 | 447,016 |
| zip | 82,304 | 52,475 | 170,682 | 798,520 |
| full | 491,592 | 260,739 | 649,197 | 2,291,344 |

CI fails when a probe grows by more than 5% (or 4 KiB); see `size-probes/README.md`.
