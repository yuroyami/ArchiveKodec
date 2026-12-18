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
for `.lzma`), lzip, zstd, brotli, lz4, lzop, ncompress and Python's zlib (raw DEFLATE and zlib).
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

The crypto suite measures the built-in provider, `BuiltInCryptoProvider`, on random data:

- AES-128 and AES-256 in ECB mode, AES-256 CBC decryption, HMAC-SHA1, and the write and read
  of one stored WinZip AES-256 entry, in MB/s of input.
- The PBKDF2 of one WinZip AES-256 entry, and the opening of a 7z AES archive that 7-Zip wrote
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

- any operation's best time is more than 2.5 times the baseline's (`max_slowdown`, per
  platform; on Kotlin/JS only for inputs of 64 KiB, `per_operation_min_bytes`), or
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

Recorded on 2026-12-16 on a shared Linux x86_64 cloud worker reporting an Intel Xeon
processor at 2.10 GHz, with four CPUs available to the process. Runtimes were OpenJDK
21.0.13, Node 22.23.5 (V8 12.4.254.21) for Kotlin/JS and Kotlin/Wasm, and Kotlin/Native
linuxX64, using Kotlin 2.5.0. Compilation finished before the separately executed runs. A smoke
run takes about 12 minutes per platform. CI runs one job per platform on `ubuntu-24.04`, a
different machine: the calibration removes its overall speed, but not every difference between
processors, so replace this baseline with the reports of a CI run (the `benchmark-results-*`
artifacts) if CI fails without a code change.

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
sustained-throughput claims; the full profile is preferable for optimization work. All 2,037
measurements, including the other corpora and small inputs, are in the
[baseline JSON](https://github.com/yuroyami/ArchiveKodec/blob/main/benchmarks/baseline.json).
Outliers for later speed work: zstd and PPMd decoding are 40 and 9 times slower on Kotlin/JS than
on the JVM, and Kotlin/Wasm decodes zstd ten times faster than Kotlin/JS.

| Operation | JVM | Kotlin/JS | Kotlin/Wasm | linuxX64 | JVM bytes allocated per call | Output bytes |
|---|---:|---:|---:|---:|---:|---:|
| `adler32` | 21,231.3 | 1,338.6 | 969.4 | 1,161.0 | 24 |  |
| `brotli.decode` | 327.9 | 20.6 | 77.2 | 128.1 | 148,791 | 65,536 |
| `brotli.decode.reference` | 402.1 | 23.9 | 92.2 | 266.5 | 174,256 | 65,536 |
| `brotli.encode.default` | 28.5 | 9.9 | 7.3 | 26.5 | 1,227,994 | 13,839 |
| `bzip2.decode` | 43.7 | 13.4 | 11.1 | 26.1 | 3,805,161 | 65,536 |
| `bzip2.decode.reference` | 44.7 | 16.3 | 9.6 | 22.3 | 3,805,161 | 65,536 |
| `bzip2.encode.1` | 11.4 | 5.7 | 0.8 | 11.9 | 1,981,532 | 8,058 |
| `bzip2.encode.9` | 14.7 | 5.4 | 1.2 | 10.4 | 2,781,531 | 8,058 |
| `compress.decode` | 68.7 | 28.6 | 37.4 | 67.2 | 726,664 | 65,536 |
| `compress.decode.reference` | 66.9 | 29.5 | 40.1 | 80.2 | 726,664 | 65,536 |
| `compress.encode.default` | 19.8 | 16.6 | 14.1 | 17.6 | 2,094,850 | 15,153 |
| `crc32` | 73,555.6 | 1,034.5 | 140.5 | 1,306.5 | 24 |  |
| `crc32c` | 1,685.4 | 1,070.0 | 143.7 | 1,136.1 | 24 |  |
| `crc64` | 569.9 | 439.7 | 56.1 | 720.8 | 48 |  |
| `deflate.decode` | 493.3 | 122.1 | 133.5 | 265.1 | 259,552 | 65,536 |
| `deflate.decode.reference` | 503.5 | 114.2 | 126.6 | 290.0 | 259,576 | 65,536 |
| `deflate.encode.1` | 75.9 | 26.8 | 11.2 | 41.6 | 452,297 | 16,205 |
| `deflate.encode.6` | 16.7 | 9.6 | 5.5 | 12.5 | 449,235 | 12,118 |
| `deflate.encode.9` | 8.8 | 6.3 | 2.7 | 6.1 | 449,143 | 12,046 |
| `deflate64.decode` | 456.7 | 131.9 | 157.6 | 236.8 | 259,864 | 65,536 |
| `deflate64.encode.default` | 14.6 | 10.7 | 4.4 | 12.9 | 580,379 | 12,138 |
| `gzip.decode` | 532.7 | 112.2 | 62.8 | 224.6 | 162,792 | 65,536 |
| `gzip.decode.reference` | 497.1 | 109.5 | 46.5 | 212.1 | 162,816 | 65,536 |
| `gzip.encode.1` | 60.0 | 24.3 | 10.0 | 42.0 | 468,744 | 16,223 |
| `gzip.encode.6` | 13.9 | 11.4 | 7.7 | 9.7 | 461,596 | 12,136 |
| `gzip.encode.9` | 6.2 | 4.9 | 3.2 | 6.7 | 461,431 | 12,064 |
| `lz4.decode` | 801.8 | 109.9 | 177.9 | 311.7 | 131,264 | 65,536 |
| `lz4.decode.reference` | 572.2 | 107.4 | 86.4 | 410.6 | 131,344 | 65,536 |
| `lz4.encode.default` | 261.1 | 131.3 | 62.2 | 143.8 | 386,752 | 29,444 |
| `lzip.decode` | 73.1 | 32.1 | 30.9 | 58.4 | 326,688 | 65,536 |
| `lzip.decode.reference` | 81.6 | 33.0 | 32.5 | 51.1 | 313,712 | 65,536 |
| `lzip.encode.default` | 15.4 | 7.2 | 5.6 | 17.7 | 837,539 | 12,614 |
| `lzma.decode` | 77.3 | 25.3 | 38.7 | 62.0 | 147,520 | 65,536 |
| `lzma.decode.reference` | 88.6 | 26.3 | 42.9 | 63.9 | 147,520 | 65,536 |
| `lzma.encode.default` | 17.9 | 7.4 | 4.3 | 19.7 | 837,515 | 12,595 |
| `lzma2.decode` | 82.7 | 25.7 | 30.6 | 59.7 | 147,520 | 65,536 |
| `lzma2.encode.default` | 15.0 | 7.0 | 8.5 | 15.9 | 915,763 | 12,589 |
| `lzop.decode` | 405.0 | 94.0 | 139.7 | 157.3 | 287,744 | 65,536 |
| `lzop.decode.reference` | 345.2 | 109.4 | 139.3 | 230.2 | 287,024 | 65,536 |
| `lzop.encode.default` | 202.6 | 129.7 | 91.5 | 135.7 | 242,272 | 22,676 |
| `lzw.decode` | 215.8 | 100.3 | 45.0 | 217.1 | 252,176 | 65,536 |
| `lzw.encode.default` | 111.0 | 82.6 | 49.7 | 103.5 | 114,640 | 16,166 |
| `packbits.decode` | 2,250.7 | 383.3 | 775.5 | 2,824.8 | 197,720 | 65,536 |
| `packbits.encode.default` | 910.3 | 336.5 | 312.6 | 426.6 | 132,136 | 66,048 |
| `palmdoc.decode` | 645.9 | 79.2 | 253.1 | 261.2 | 171,824 | 65,536 |
| `palmdoc.encode.default` | 48.9 | 52.4 | 11.2 | 50.5 | 370,033 | 17,693 |
| `ppmd.decode` | 23.9 | 4.2 | 4.2 | 15.4 | 1,198,090 | 65,536 |
| `ppmd.encode.default` | 27.1 | 5.0 | 6.1 | 21.1 | 1,096,138 | 7,174 |
| `snappy-framed.decode` | 380.0 | 89.6 | 56.2 | 278.7 | 217,344 | 65,536 |
| `snappy-framed.encode.default` | 173.5 | 102.2 | 27.5 | 133.8 | 303,656 | 20,668 |
| `snappy.decode` | 658.8 | 104.5 | 203.6 | 511.4 | 65,552 | 65,536 |
| `snappy.encode.default` | 202.2 | 128.9 | 40.7 | 182.8 | 151,816 | 20,650 |
| `xxhash32` | 3,642.5 | 1,565.7 | 225.9 | 1,907.0 | 24 |  |
| `xz.decode` | 64.0 | 31.0 | 28.1 | 43.1 | 147,792 | 65,536 |
| `xz.decode.reference` | 64.8 | 34.3 | 29.3 | 57.1 | 147,792 | 65,536 |
| `xz.encode.default` | 15.5 | 7.0 | 6.2 | 11.8 | 928,587 | 12,648 |
| `zlib.decode` | 575.6 | 90.5 | 128.3 | 212.3 | 259,696 | 65,536 |
| `zlib.decode.reference` | 453.4 | 108.9 | 134.6 | 193.3 | 259,728 | 65,536 |
| `zlib.encode.1` | 71.0 | 21.6 | 11.7 | 36.7 | 501,360 | 16,211 |
| `zlib.encode.6` | 15.1 | 11.6 | 6.2 | 9.6 | 494,211 | 12,124 |
| `zlib.encode.9` | 6.9 | 6.2 | 3.1 | 4.6 | 494,047 | 12,052 |
| `zstd.decode` | 148.4 | 8.8 | 56.7 | 201.0 | 131,976 | 65,536 |
| `zstd.decode.reference` | 316.8 | 8.5 | 52.6 | 211.0 | 150,920 | 65,536 |
| `zstd.encode.default` | 26.6 | 10.0 | 8.6 | 12.5 | 1,024,330 | 18,148 |

| JDK reference | JVM |
|---|---:|
| `jdk.adler32` | 21,576.1 |
| `jdk.crc32` | 57,186.7 |
| `jdk.crc32c` | 51,736.3 |
| `jdk.deflate.decode` | 590.4 |
| `jdk.deflate.encode.1` | 144.2 |
| `jdk.deflate.encode.6` | 27.5 |
| `jdk.deflate.decode`, stored blocks | 6,476.8 |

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
