# Fuzzing

Coverage-guided fuzz harnesses for the core, run with [Jazzer](https://github.com/CodeIntelligenceTesting/jazzer)
on the JVM. They check the promises in [SECURITY.md](../SECURITY.md): a decoder or reader either
returns output within `ArchiveLimits` or throws an `ArchiveException`. Any other exception, an
endless loop, or memory past the fuzzer's cap is a finding.

| Harness | What it does |
| --- | --- |
| `CodecFuzzer` | Decodes the input with one decoder of `Codecs.REGISTRY`, chosen with `-Dfuzz.codec=<id>`: as a whole array, streamed from a source that hands out uneven pieces into a sink, pulled piece by piece through `source`, and, for a `SplittableDecoder`, part by part as `archivekodec-parallel` does. A stream, a pull or a split that succeeds with other bytes than the array is a finding |
| `ArchiveFuzzer` | Opens the input as an archive (`-Dfuzz.format=<id>`, or `any` to detect it), lists it, reads every entry whole, then again into a sink (the streaming readers of ZIP, CAB, 7z and RAR), so state a failed read leaves behind is exercised, then piece by piece through `open`, then all at once through `readEach` (the solid paths of 7z, WIM and RPM) |
| `StreamReaderFuzzer` | Reads the input with `ZipStreamReader`, `TarStreamReader`, `ArStreamReader` or `CpioStreamReader` (`-Dfuzz.format=zip`, `tar`, `ar` or `cpio`) from a source that hands out uneven pieces, and for tar also pushes it through a `TarStreamSink` |

Both use small limits (16 MiB of output, 64 MiB of decoder memory), so a broken limit shows long
before the 4 GiB memory cap. `ArchiveFuzzer` supplies the password `password`, to reach the
decryption paths.

```bash
python3 scripts/fuzz.py archive --seconds 3600 --seeds path/to/sample/archives
python3 scripts/fuzz.py codec --codec zstd
python3 scripts/fuzz.py stream --format tar
```

`python3 scripts/fuzz.py list` prints every target, one per decoder and format of the registries,
as the JSON matrix the nightly workflow and the pull-request workflow (`fuzz-pr.yml`, 5 minutes per
target) fuzz, so a new codec or format is fuzzed without a workflow edit.

A format with checksums in its header needs valid samples to start from. Without them the targets of
7z, WIM, DMG, xz, lzop, framed Snappy and RPM hardly get past the header. Pass a folder of small
archives with `--seeds`; the option can be repeated.

The script builds the core's JVM jars, downloads Jazzer 0.24.0 from Maven Central and checks its
SHA-256, and keeps the corpus and findings under `build/fuzz/`. A finding is a `crash-*` file.
Once it is fixed, add it under `archivekodec/testResources@jvm/fuzz-regressions/` (see the README
there), and a common test runs it on every platform.

The release bar for 1.0, set in [#154](https://github.com/yuroyami/ArchiveKodec/issues/154), is
30 days of continuous fuzzing with no open finding.
