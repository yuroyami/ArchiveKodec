# Size probes

What a consumer pays in binary size for using ArchiveKodec, measured on four small programs
over the public API (design/stage-1-measurement.md, M4):

| Probe | Uses |
|---|---|
| empty | `ArchiveKodec.VERSION` only |
| zlib | `Zlib.decompress` |
| zip | `ZipReader` over a byte array, reading one stored and one DEFLATE entry |
| full | `ArchiveKodec.open` and one round trip through every codec of `Codecs.REGISTRY` |

`probes/` holds the four functions; each `<probe>-<platform>/` module is an app whose `main`
calls one, so each build keeps only what that probe reaches. Each probe is built four ways:

- **JVM**: R8 (`--release`, keeping only `main`) shrinks the app and its jars to dex against the
  Android SDK's `android.jar`; the dex size is reported.
- **JS**: the Kotlin/JS production build, bundled and minified by esbuild; the gzip size.
- **wasmJs**: the production `.wasm`, optimized by Binaryen's `wasm-opt -Oz`.
- **linuxX64**: the release executable, stripped.

`versions.json` pins R8 (with its SHA-256), esbuild and Binaryen; `run.py` fetches them into
`build/tools`. It needs Node and npm, `strip`, a JDK, and an Android SDK platform
(`ANDROID_HOME`).

```bash
python3 size-probes/run.py
```

It prints a table, compares it with `baseline.json`, and fails when a size grows by more than
5% or 4 KiB, whichever is larger. A change expected to grow a probe records the baseline again
in the same pull request:

```bash
python3 size-probes/run.py --update-baseline
```

It also runs the zlib probe on a plain JVM with `-verbose:class` and fails when a class it loads
comes from an ArchiveKodec module other than `archivekodec-base` and `archivekodec-flate`: an
image decoder that only inflates must not load the archive formats.

## Baseline

Recorded on x86-64 Linux with Kotlin 2.5.0, R8 9.6.3, esbuild 0.28.2 and Binaryen 132, in bytes:

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| empty | 844 | 2,062 | 15,012 | 381,800 |
| zlib | 23,488 | 14,174 | 33,891 | 447,016 |
| zip | 82,304 | 52,475 | 170,682 | 798,520 |
| full | 491,592 | 260,739 | 649,197 | 2,291,344 |
