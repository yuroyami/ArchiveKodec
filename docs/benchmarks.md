# Benchmarks

The `benchmarks` module runs the same Kotlin corpus generator, codec calls and
checksum calls on JVM and Kotlin/JS (Node). It is a development tool and is not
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
The runner finishes compilation first, then runs JVM and Node one after the other,
so no compilation overlaps a measurement run. The `benchmarks-jvm` and `benchmarks-js`
apps hold the entry points for the two runtimes.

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

## Compression ratios

Compressed sizes do not depend on speed, so they have their own harness:
`scripts/compression-ratios.py` measures every encoder on the Silesia Corpus next to the
reference tools, and `--memory` finds the heap each codec needs.
[Compression ratios](compression.md#compression-ratios) and [Memory](compression.md#memory)
show the results and how to reproduce them.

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
baseline. The CI benchmark job runs both runtimes, requires every expected case and
the same operations as the baseline, and checks corpus identities.

Times are compared after calibration. Before and after the suite, each runtime times a
bitwise CRC-32 over 1 MiB with no table, which measures the machine and not the library.
Every time is divided by the mean of those two, in the report and in the baseline, so a
slower or faster runner cancels out. The gate then fails when:

- any operation's best time is more than 10% slower than the baseline's (`max_slowdown`), or
- the geometric mean over all operations is more than 5% slower (`max_mean_slowdown`).

Shared runners stall now and then, so before failing, the runner times the failing operations
once more, with fresh calibration, and keeps the faster run of each; a re-run result is marked
`"rerun": true`. These limits catch real regressions on a quiet runner and may still flag
noise on a busy one: read the report before treating a failure as a regression. They are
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
21.0.13 and Node 22.23.5 (V8 12.4.254.21), using Kotlin 2.5.0. Compilation finished before
the separately executed JVM and Node runs. The smoke run takes about 12 minutes, or about 20
with re-runs. CI runs on `ubuntu-24.04`, a different machine: the calibration removes its
overall speed, but not every difference between processors, so replace this baseline with
the report of a CI run (the `benchmark-results` artifact) if CI fails without a code change.

The limits come from two identical runs on this worker. After one re-run, single operations
still varied up to 1.8 times on the JVM and 2.2 times on Node, while each platform's geometric
mean stayed within 8%. So an operation fails beyond 2 times its baseline time on the JVM and 2.5
times on Node, and a platform fails when its geometric mean is more than 10% slower. That is five
to ten times tighter than the 10x gate before it, and the mean catches a broad slowdown of a few
percent per operation. Tighter per-operation limits need a quiet, dedicated machine.

Representative **64 KiB text** results, in decimal MB/s of input. `.decode.reference` reads a
reference tool's stream. These are short smoke measurements on a shared machine, not
sustained-throughput claims; the full profile is preferable for optimization work. All 1,047
measurements, including the other corpora and small inputs, are in the
[baseline JSON](https://github.com/yuroyami/ArchiveKodec/blob/main/benchmarks/baseline.json).
Two outliers stand out for later speed work: zstd and PPMd decoding are 40 and 9 times slower
on Node than on the JVM.

| Operation | Kotlin JVM | Kotlin/JS | JVM bytes allocated per call | Output bytes |
|---|---:|---:|---:|---:|
| `adler32` | 28,473.4 | 1,631.6 | 24 |  |
| `brotli.decode` | 223.0 | 23.9 | 148,824 | 65,536 |
| `brotli.decode.reference` | 497.8 | 22.3 | 174,256 | 65,536 |
| `brotli.encode.default` | 28.1 | 12.6 | 1,232,896 | 13,839 |
| `bzip2.decode` | 53.4 | 15.0 | 3,805,161 | 65,536 |
| `bzip2.decode.reference` | 45.3 | 18.7 | 3,805,161 | 65,536 |
| `bzip2.encode.1` | 11.1 | 7.0 | 1,981,532 | 8,058 |
| `bzip2.encode.9` | 14.0 | 5.5 | 2,781,532 | 8,058 |
| `compress.decode` | 60.4 | 27.2 | 726,664 | 65,536 |
| `compress.decode.reference` | 74.7 | 27.7 | 726,665 | 65,536 |
| `compress.encode.default` | 26.0 | 14.4 | 2,094,850 | 15,153 |
| `crc32` | 57,637.1 | 1,044.0 | 24 |  |
| `crc32c` | 1,701.4 | 1,313.2 | 24 |  |
| `crc64` | 697.6 | 442.1 | 48 |  |
| `deflate.decode` | 452.7 | 102.6 | 259,552 | 65,536 |
| `deflate.decode.reference` | 490.5 | 130.2 | 259,576 | 65,536 |
| `deflate.encode.1` | 55.8 | 26.6 | 452,297 | 16,205 |
| `deflate.encode.6` | 13.6 | 11.2 | 449,235 | 12,118 |
| `deflate.encode.9` | 7.0 | 4.9 | 449,143 | 12,046 |
| `deflate64.decode` | 473.0 | 128.5 | 259,864 | 65,536 |
| `deflate64.encode.default` | 13.7 | 8.2 | 580,379 | 12,138 |
| `gzip.decode` | 561.3 | 107.4 | 162,792 | 65,536 |
| `gzip.decode.reference` | 547.3 | 104.7 | 162,816 | 65,536 |
| `gzip.encode.1` | 68.4 | 23.3 | 468,744 | 16,223 |
| `gzip.encode.6` | 13.7 | 8.1 | 461,595 | 12,136 |
| `gzip.encode.9` | 9.0 | 6.2 | 461,431 | 12,064 |
| `lz4.decode` | 811.7 | 98.7 | 131,264 | 65,536 |
| `lz4.decode.reference` | 662.6 | 92.0 | 131,344 | 65,536 |
| `lz4.encode.default` | 247.7 | 129.6 | 386,752 | 29,444 |
| `lzip.decode` | 73.6 | 19.6 | 326,688 | 65,536 |
| `lzip.decode.reference` | 81.2 | 25.5 | 313,712 | 65,536 |
| `lzip.encode.default` | 20.0 | 7.0 | 837,539 | 12,614 |
| `lzma.decode` | 71.6 | 25.8 | 147,520 | 65,536 |
| `lzma.decode.reference` | 84.6 | 35.6 | 147,520 | 65,536 |
| `lzma.encode.default` | 16.9 | 6.3 | 837,515 | 12,595 |
| `lzma2.decode` | 74.7 | 23.4 | 147,520 | 65,536 |
| `lzma2.encode.default` | 16.0 | 8.7 | 915,763 | 12,589 |
| `lzop.decode` | 338.1 | 86.6 | 287,744 | 65,536 |
| `lzop.decode.reference` | 349.1 | 86.8 | 287,024 | 65,536 |
| `lzop.encode.default` | 194.9 | 111.5 | 242,240 | 22,676 |
| `lzw.decode` | 214.7 | 94.7 | 252,176 | 65,536 |
| `lzw.encode.default` | 114.5 | 77.9 | 114,640 | 16,166 |
| `packbits.decode` | 2,335.5 | 326.8 | 197,752 | 65,536 |
| `packbits.encode.default` | 1,060.2 | 231.8 | 132,136 | 66,048 |
| `palmdoc.decode` | 673.4 | 84.2 | 171,824 | 65,536 |
| `palmdoc.encode.default` | 49.5 | 41.2 | 370,032 | 17,693 |
| `ppmd.decode` | 31.9 | 3.5 | 1,198,089 | 65,536 |
| `ppmd.encode.default` | 27.3 | 4.7 | 1,096,137 | 7,174 |
| `snappy-framed.decode` | 362.6 | 89.7 | 217,432 | 65,536 |
| `snappy-framed.encode.default` | 183.2 | 98.8 | 303,656 | 20,668 |
| `snappy.decode` | 739.2 | 114.3 | 65,552 | 65,536 |
| `snappy.encode.default` | 287.7 | 123.2 | 151,816 | 20,650 |
| `xxhash32` | 4,812.9 | 1,764.0 | 24 |  |
| `xz.decode` | 83.5 | 22.3 | 147,792 | 65,536 |
| `xz.decode.reference` | 73.5 | 32.9 | 147,792 | 65,536 |
| `xz.encode.default` | 15.6 | 6.4 | 928,587 | 12,648 |
| `zlib.decode` | 461.3 | 140.1 | 259,696 | 65,536 |
| `zlib.decode.reference` | 428.9 | 113.5 | 259,728 | 65,536 |
| `zlib.encode.1` | 59.9 | 23.9 | 501,361 | 16,211 |
| `zlib.encode.6` | 13.6 | 10.1 | 494,211 | 12,124 |
| `zlib.encode.9` | 8.5 | 6.2 | 494,047 | 12,052 |
| `zstd.decode` | 269.3 | 6.4 | 131,958 | 65,536 |
| `zstd.decode.reference` | 272.5 | 5.5 | 150,924 | 65,536 |
| `zstd.encode.default` | 26.2 | 9.7 | 1,024,330 | 18,148 |

| JDK reference | JVM |
|---|---:|
| `jdk.adler32` | 21,928.7 |
| `jdk.crc32` | 76,891.5 |
| `jdk.crc32c` | 79,981.5 |
| `jdk.deflate.decode` | 735.8 |
| `jdk.deflate.encode.1` | 171.2 |
| `jdk.deflate.encode.6` | 27.2 |
| `jdk.deflate.decode`, stored blocks | 5,394.4 |
