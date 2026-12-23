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

Recorded on 2026-12-22 on a shared Linux x86_64 cloud worker reporting an Intel Xeon processor at
2.30 GHz, with four CPUs available to the process. Runtimes were OpenJDK 25.0.5.1, Node 26.15.1
(V8 14.6.202.34) for Kotlin/JS and Kotlin/Wasm, and Kotlin/Native linuxX64, using Kotlin 2.5.0.
Compilation finished before the separately executed runs. Each row is the slower of two full runs,
expressed in the first run's calibration. A smoke run takes about 8 minutes per platform.

CI runs one job per platform on `ubuntu-24.04`, a different machine. The calibration removes its
overall speed, but not every difference between processors. If CI fails without a code change,
replace this baseline with the reports of CI runs (the `benchmark-results-*` artifacts), and keep the
slowest of them for each row. The baseline of 2026-12-19 was made that way: across three CI runs of
one code, a single operation varied up to 4.5 times after calibration, and the geometric mean of a
whole run up to 1.5 times on the JVM. The gate catches an operation 2.5 times slower than recorded, and
a platform 15% slower in its mean. Finer comparisons need a dedicated machine.

A CI run once measured the JVM's CRC-32 4 times slower, and the JDK's own `jdk.crc32` just as
slow: on the JVM, `crc32`, `adler32` and `crc32c` hand off to `java.util.zip`, whose speed is the
CPU's CRC instructions, which the calibration loop does not measure. So the gate holds those three
to their JDK reference in the same run (within the 2.5x limit), which fails if the hand-off is
lost, and leaves them and the `jdk.*` references out of the baseline comparison and the mean.

Another run, with no codec changed, measured Kotlin/JS `lzx.decode` of the 64 KiB runs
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
sustained-throughput claims; the full profile is preferable for optimization work. All 2,477
measurements, including the other corpora and small inputs, are in the
[baseline JSON](https://github.com/yuroyami/ArchiveKodec/blob/main/benchmarks/baseline.json).

| Operation | JVM | Kotlin/JS | Kotlin/Wasm | linuxX64 | JVM bytes allocated per call | Output bytes |
|---|---:|---:|---:|---:|---:|---:|
| `adler32` | 14,948.0 | 1,029.1 | 935.6 | 1,467.2 | 40 |  |
| `brotli.decode` | 140.7 | 54.0 | 108.9 | 150.6 | 174,520 | 65,536 |
| `brotli.decode.reference` | 258.1 | 54.7 | 115.2 | 142.7 | 174,344 | 65,536 |
| `brotli.encode.default` | 0.6 | 0.1 | 0.2 | 0.5 | 8,995,570 | 11,200 |
| `bzip2.decode` | 39.9 | 23.6 | 17.9 | 30.4 | 3,768,377 | 65,536 |
| `bzip2.decode.reference` | 40.0 | 17.0 | 18.5 | 28.6 | 3,768,377 | 65,536 |
| `bzip2.encode.1` | 11.5 | 3.5 | 4.9 | 8.4 | 2,347,252 | 8,058 |
| `bzip2.encode.9` | 11.8 | 3.4 | 4.6 | 8.5 | 3,147,252 | 8,058 |
| `compress.decode` | 136.0 | 28.3 | 56.5 | 85.2 | 726,880 | 65,536 |
| `compress.decode.reference` | 119.6 | 28.5 | 54.9 | 84.8 | 726,880 | 65,536 |
| `compress.encode.default` | 62.0 | 28.8 | 40.0 | 58.4 | 564,440 | 15,153 |
| `crc32` | 69,388.1 | 503.9 | 328.7 | 1,098.5 | 24 |  |
| `crc32c` | 62,958.4 | 504.3 | 345.2 | 1,105.9 | 24 |  |
| `crc64` | 441.9 | 282.9 | 129.5 | 874.2 | 48 |  |
| `deflate.decode` | 477.5 | 82.8 | 149.8 | 253.8 | 259,520 | 65,536 |
| `deflate.decode.reference` | 471.8 | 70.6 | 142.5 | 315.0 | 259,544 | 65,536 |
| `deflate.encode.1` | 100.3 | 41.2 | 50.8 | 115.4 | 454,680 | 16,205 |
| `deflate.encode.6` | 17.4 | 7.1 | 10.0 | 18.6 | 451,643 | 12,118 |
| `deflate.encode.9` | 7.8 | 4.1 | 4.0 | 9.1 | 451,550 | 12,046 |
| `deflate64.decode` | 442.2 | 80.4 | 191.8 | 312.3 | 259,832 | 65,536 |
| `deflate64.encode.default` | 16.0 | 9.5 | 8.4 | 16.6 | 582,803 | 12,138 |
| `gzip.decode` | 512.1 | 67.0 | 120.3 | 269.5 | 162,760 | 65,536 |
| `gzip.decode.reference` | 528.6 | 77.8 | 104.0 | 273.3 | 162,784 | 65,536 |
| `gzip.encode.1` | 106.9 | 36.5 | 36.8 | 95.8 | 471,048 | 16,223 |
| `gzip.encode.6` | 16.4 | 10.2 | 8.0 | 17.4 | 463,923 | 12,136 |
| `gzip.encode.9` | 8.4 | 5.5 | 4.6 | 9.1 | 463,758 | 12,064 |
| `lz4.decode` | 862.2 | 202.4 | 194.3 | 585.2 | 131,664 | 65,536 |
| `lz4.decode.reference` | 780.6 | 145.4 | 183.3 | 498.1 | 131,760 | 65,536 |
| `lz4.encode.default` | 294.7 | 46.4 | 62.9 | 155.7 | 386,680 | 29,415 |
| `lzfse.decode` | 126.6 | 14.9 | 92.2 | 176.2 | 326,448 | 65,536 |
| `lzfse.decode.reference` | 177.7 | 14.8 | 94.6 | 173.4 | 326,230 | 65,536 |
| `lzfse.encode.default` | 22.8 | 7.1 | 13.2 | 24.3 | 741,522 | 14,850 |
| `lzip.decode` | 71.2 | 29.6 | 42.9 | 62.9 | 148,016 | 65,536 |
| `lzip.decode.reference` | 71.8 | 33.6 | 42.0 | 62.7 | 148,016 | 65,536 |
| `lzip.encode.default` | 1.9 | 0.8 | 0.8 | 1.5 | 1,295,709 | 11,171 |
| `lzma.decode` | 66.1 | 34.9 | 43.7 | 80.5 | 147,529 | 65,536 |
| `lzma.decode.reference` | 93.1 | 37.7 | 43.9 | 82.3 | 147,528 | 65,536 |
| `lzma.encode.default` | 1.9 | 0.8 | 0.8 | 2.0 | 1,295,653 | 11,153 |
| `lzma2.decode` | 84.2 | 33.9 | 43.5 | 84.7 | 147,912 | 65,536 |
| `lzma2.encode.default` | 1.8 | 0.8 | 0.8 | 1.5 | 1,373,573 | 11,147 |
| `lznt1.decode` | 400.3 | 171.3 | 161.5 | 270.9 | 200,784 | 65,536 |
| `lznt1.encode.default` | 35.4 | 25.6 | 20.4 | 31.1 | 88,913 | 18,405 |
| `lzo1x.decode` | 524.9 | 73.9 | 226.2 | 333.6 | 131,128 | 65,536 |
| `lzo1x.encode.default` | 325.3 | 126.0 | 173.3 | 179.2 | 121,080 | 22,622 |
| `lzop.decode` | 371.1 | 55.2 | 155.9 | 202.2 | 353,872 | 65,536 |
| `lzop.decode.reference` | 331.4 | 58.7 | 153.1 | 212.9 | 353,152 | 65,536 |
| `lzop.encode.default` | 257.0 | 97.5 | 116.9 | 191.4 | 242,312 | 22,676 |
| `lzvn.decode` | 449.2 | 175.8 | 182.7 | 296.9 | 131,072 | 65,536 |
| `lzvn.encode.default` | 32.5 | 12.3 | 17.1 | 32.8 | 617,785 | 19,487 |
| `lzw.decode` | 230.4 | 125.3 | 159.0 | 154.4 | 172,192 | 65,536 |
| `lzw.encode.default` | 127.5 | 68.0 | 102.7 | 89.6 | 114,712 | 16,166 |
| `lzx.decode` | 377.6 | 94.2 | 133.8 | 258.8 | 419,176 | 65,536 |
| `lzx.encode.default` | 1.5 | 1.0 | 0.9 | 1.7 | 3,414,029 | 11,794 |
| `packbits.decode` | 2,169.9 | 753.6 | 1,639.9 | 1,762.5 | 131,120 | 65,536 |
| `packbits.encode.default` | 857.8 | 316.1 | 253.3 | 590.8 | 132,136 | 66,048 |
| `palmdoc.decode` | 707.8 | 202.0 | 228.5 | 294.5 | 131,096 | 65,536 |
| `palmdoc.encode.default` | 48.3 | 37.2 | 21.5 | 33.2 | 370,065 | 17,693 |
| `ppmd.decode` | 21.5 | 4.4 | 4.1 | 11.6 | 1,198,195 | 65,536 |
| `ppmd.encode.default` | 19.6 | 4.8 | 4.6 | 13.6 | 1,096,402 | 7,349 |
| `snappy-framed.decode` | 541.1 | 140.4 | 102.9 | 319.7 | 217,360 | 65,536 |
| `snappy-framed.encode.default` | 328.2 | 72.0 | 62.7 | 168.6 | 303,632 | 20,670 |
| `snappy.decode` | 846.1 | 301.8 | 251.0 | 810.1 | 65,552 | 65,536 |
| `snappy.encode.default` | 401.7 | 111.0 | 161.6 | 263.1 | 151,808 | 20,652 |
| `xpress-huffman.decode` | 218.8 | 146.5 | 168.8 | 231.7 | 330,128 | 65,536 |
| `xpress-huffman.encode.default` | 22.0 | 14.1 | 7.1 | 17.1 | 4,584,362 | 12,981 |
| `xxhash32` | 4,024.2 | 1,059.7 | 678.0 | 5,171.5 | 24 |  |
| `xz.decode` | 66.1 | 24.4 | 35.3 | 60.5 | 148,992 | 65,536 |
| `xz.decode.reference` | 64.0 | 24.3 | 34.1 | 58.7 | 148,992 | 65,536 |
| `xz.encode.default` | 1.9 | 0.7 | 0.8 | 1.5 | 1,374,309 | 11,204 |
| `zlib.decode` | 413.7 | 77.4 | 124.5 | 248.8 | 259,664 | 65,536 |
| `zlib.decode.reference` | 433.5 | 79.9 | 107.1 | 251.7 | 259,696 | 65,536 |
| `zlib.encode.1` | 106.3 | 39.5 | 39.0 | 72.2 | 503,760 | 16,211 |
| `zlib.encode.6` | 16.5 | 9.8 | 8.7 | 13.3 | 496,635 | 12,124 |
| `zlib.encode.9` | 8.5 | 5.4 | 4.7 | 8.7 | 496,470 | 12,052 |
| `zstd.decode` | 368.7 | 18.7 | 100.3 | 202.5 | 141,459 | 65,536 |
| `zstd.decode.reference` | 368.8 | 19.0 | 102.2 | 204.4 | 141,741 | 65,536 |
| `zstd.encode.default` | 89.5 | 9.7 | 23.7 | 50.7 | 836,105 | 13,944 |

| JDK reference | JVM |
|---|---:|
| `jdk.adler32` | 20,088.3 |
| `jdk.crc32` | 60,689.6 |
| `jdk.crc32c` | 61,831.1 |
| `jdk.deflate.decode` | 553.0 |
| `jdk.deflate.encode.1` | 162.5 |
| `jdk.deflate.encode.6` | 26.3 |

## Binary size

`size-probes/` measures what a consumer pays in size: four programs (`ArchiveKodec.VERSION`
alone, one zlib stream, one ZIP, and everything) built for the JVM through R8, for Kotlin/JS
through esbuild, for wasmJs through `wasm-opt -Oz`, and for linuxX64, in bytes:

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| empty | 844 | 2,078 | 18,201 | 386,472 |
| zlib | 24,628 | 14,612 | 35,542 | 448,648 |
| zip | 98,928 | 63,858 | 194,921 | 860,968 |
| full | 1,015,308 | 540,446 | 1,363,584 | 4,456,688 |

CI fails when a probe grows by more than 5% (or 4 KiB); see `size-probes/README.md`.
