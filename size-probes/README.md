# Size probes

What a consumer pays in binary size for using ArchiveKodec, measured on five small programs
over the public API:

| Probe | Uses |
|---|---|
| empty | `ArchiveKodec.VERSION` only |
| zlib | `Zlib.decompress` |
| zip | `ZipReader` over a byte array, reading one stored and one DEFLATE entry |
| basic-zip | The same, from a consumer of `archivekodec-zip` alone rather than the umbrella |
| full | `ArchiveKodec.open` and one round trip through every codec of `Codecs.REGISTRY` |

`probes/` holds four of the functions and `probes-basic/`, which depends on `archivekodec-zip`
alone, the basic-zip one; each `<probe>-<platform>/` module is an app whose `main` calls one, so
each build keeps only what that probe reaches. Each probe is built four ways:

- **JVM**: R8 (`--release`, keeping only `main`) shrinks the app and its jars to dex against the
  Android SDK's `android.jar`; the dex size is reported.
- **JS**: the Kotlin/JS production build, bundled and minified by esbuild; the gzip size.
- **wasmJs**: the production `.wasm`, optimized by Binaryen's `wasm-opt -Oz`.
- **linuxX64**: the release executable, stripped.

`versions.json` pins R8 (with its SHA-256), esbuild and Binaryen, and the Android SDK platform
whose `android.jar` R8 compiles against (`android-37.2`, the one CI installs); `run.py` fetches the
tools into `build/tools`. It needs Node and npm, `strip`, a JDK 21 (`JAVA_HOME`, or `java` on
`PATH`), and that SDK platform (`ANDROID_HOME`).

```bash
python3 size-probes/run.py
```

It prints a table, with the baseline's size before the new one where they differ, compares it
with `baseline.json`, the budget of every probe on every platform, and fails when a size grows by
more than 5% or 4 KiB, whichever is larger. A change expected to grow a probe records the baseline again
in the same pull request:

```bash
python3 size-probes/run.py --update-baseline
```

It also runs two probes on a plain JVM with `-verbose:class`. The zlib probe fails when a class it
loads comes from an ArchiveKodec module other than `archivekodec-base` and `archivekodec-flate`:
an image decoder that only inflates must not load the archive formats. The basic-zip probe fails
when one comes from outside `archivekodec-zip` and the modules it uses (`modules.toml`).

On JS it also builds `unused-js`, an app that depends on ArchiveKodec and never calls it, and
`none-js`, the same app with no dependency, and fails unless they are the same size: an unused
dependency costs nothing.

## Baseline

Recorded on x86-64 Linux with Kotlin 2.5.0, R8 9.6.3, esbuild 0.28.2 and Binaryen 132, in bytes,
after the module split (Stage 3). The full probe grew by about 12% over Stage 2, which made every
codec and reader stream; the split itself costs the zip probe 1.8 KB on the JVM, the messages that
name the module for a missing method. basic-zip and zip are the same size: R8 and the other
shrinkers already kept only what the zip probe reaches, and the split makes that a dependency
boundary a consumer can see.

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| empty | 844 | 2,081 | 15,013 | 384,936 |
| zlib | 23,488 | 14,174 | 33,891 | 447,016 |
| zip | 84,136 | 52,976 | 172,293 | 804,200 |
| basic-zip | 84,136 | 52,976 | 172,296 | 804,200 |
| full | 552,452 | 283,950 | 732,102 | 2,547,952 |

Recorded again at the close of Stage 6 for JS, wasmJs and
linuxX64; the JVM row is still the one before it, since R8 needs the Android SDK's `android.jar`,
which the size-probe job installs. zip and basic-zip grow by 3 KB in JS gzip, 9.8 KB in wasm and
28 KB native for Stage 7's split and byte-split ZIP reading (`ConcatenatedSource`,
`VolumeResolver`): no writer class is reached. zlib is unchanged. The full probe grows by 25% in
JS, 29% in wasm and 27% native: the encoders Stage 6 added to `Codecs.REGISTRY` (LZX, XPRESS and
LZFSE among them), and the readers Stage 7
added to `ArchiveKodec.open`. The full probe reaches no archive writer either.

| Probe | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|
| empty | 2,081 | 15,555 | 386,344 |
| zlib | 14,173 | 33,891 | 447,016 |
| zip | 59,523 | 191,088 | 866,856 |
| basic-zip | 59,523 | 191,091 | 866,888 |
| full | 516,180 | 1,269,243 | 4,219,600 |

The JVM row was recorded again on 2026-12-19, from the size-probe job of CI run 50448272510 at
7f8719e (R8 against `android-37.2`'s `android.jar`), since no machine with the Android SDK had
measured it since Stage 4. It is 33% larger for the full probe, the JVM share of the Stage 6 and 7
growth above. Built from 7d621bd (the close of Stage 6), the full probe is 957,360 bytes against the
same `android.jar`, so it grew 1.5% since, close to its 1.8% in JS and 1.5% in wasm over the same
commits: nothing new is reached on the JVM alone.

| Probe | JVM, R8 dex |
|---|---:|
| empty | 844 |
| zlib | 23,876 |
| zip | 94,792 |
| basic-zip | 94,804 |
| full | 971,848 |

Recorded again after the core rework for 1.0.0-beta01. The zip probe grows by 4% on the JVM, 7% in JS and
2% in wasm, and shrinks by 1% on native. The full probe grows by 4% to 7%.

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| empty | 844 | 2,078 | 18,201 | 386,472 |
| zlib | 24,628 | 14,612 | 35,542 | 448,648 |
| zip | 98,928 | 63,858 | 194,921 | 860,968 |
| basic-zip | 98,928 | 63,861 | 194,924 | 861,000 |
| full | 1,015,308 | 540,446 | 1,363,584 | 4,456,688 |
