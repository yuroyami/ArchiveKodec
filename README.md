<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="ArchiveKodec, archives and compression in pure Kotlin for Kotlin Multiplatform. ZIP, 7z, TAR, gzip, xz, zstd, brotli and more. Targets: Android, iOS, macOS, JVM, Linux, Windows, JS and Wasm. The Gradle line is implementation(&quot;io.github.yuroyami:archivekodec:1.0.0-beta01&quot;).">
  </picture>
</p>

Compression and archive formats in pure Kotlin, for Kotlin Multiplatform. Gunzip a buffer or
read a ZIP on iOS and in the browser, as well as on the JVM, from one shared codebase.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the
direction and review of its author.</sub>

[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

**[Documentation](docs/index.md)**: a guide for each task, the format tables and the limits.

`java.util.zip` exists on the JVM and Android and nowhere else. A Kotlin Multiplatform project
that reads or writes archives usually adds a cinterop binding on iOS and a JavaScript shim on
the web, which means a native build and a different code path for each target. ArchiveKodec
implements the formats in `commonMain` instead. There is no JNI, no cinterop and no native
binary, and the core artifact depends on `kotlin-stdlib` and nothing else.

## Install

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.yuroyami:archivekodec:1.0.0-beta01")
            // Optional: a file source, extract and kotlinx-io adapters.
            implementation("io.github.yuroyami:archivekodec-io:1.0.0-beta01")
        }
        // Optional: the platform's AES, faster for large encrypted archives. Not on JS or Wasm.
        jvmMain.dependencies {
            implementation("io.github.yuroyami:archivekodec-crypto:1.0.0-beta01")
        }
    }
}
```

Gradle needs Kotlin 2.5.0 or newer, and the Kotlin Toolchain 0.15.0 or newer, because the libraries use the Kotlin
Archive format (KAR). A project for the JVM or Android alone can use Kotlin 2.4. The JVM needs Java 8 or newer, and
Android needs minSdk 21.
[Install](docs/index.md#install) covers the Kotlin Toolchain and Maven. 0.1.0 is on Maven
Central under the older name `io.github.yuroyami:kitearchive`.

## Usage

### Compress and decompress

```kotlin
val gz = Codecs.GZIP.compress(bytes)
val raw = Codecs.DEFLATE.compress(bytes)
val back = ArchiveKodec.decompress(gz) // detects gzip, zlib, bzip2, xz, lzip, zstd, LZ4, lzop, Unix compress and framed Snappy
```

Every codec takes a `ByteArray` and returns one. Codecs also decode from a source to a sink, and
encode to a sink piece by piece, so the data can be larger than memory. See [Compression](docs/compression.md).

### Read an archive

```kotlin
ArchiveKodec.open(bytes).use { reader ->
    for (entry in reader.entries()) {
        if (entry.isDirectory) continue
        val content = reader.read(entry)
        val path = PathGuard.sanitize(entry.name) // a safe relative path for this entry
    }
}
```

`open` detects the format and removes one compression layer, so a `.tar.gz` or `.tar.xz` opens
in one call. A listing keeps every name as stored, so always build the output path with
`PathGuard.sanitize`; `extract` does that for you and refuses a name such as `../../etc/passwd`. See [Reading archives](docs/reading.md) and
[Entry names and Zip-Slip](docs/entry-names.md).

### Write a ZIP

```kotlin
val zip = ZipWriter.write(
    listOf(
        EntrySpec.file("readme.txt", text) { method = CodecId.STORE },
        EntrySpec.file("data.bin", payload),  // deflated
    ),
)
```

Every archive format below has a writer too, except RAR and UDF. See [Writing archives](docs/writing.md).

### Extract a file from disk

```kotlin
val source = FileRandomAccessSource(path)
// The reader closes the source, but only once it exists: close it yourself if open throws.
val reader = try { ArchiveKodec.open(source) } catch (e: Throwable) { source.close(); throw e }
reader.use {
    reader.extract(reader.entries()) { entry ->
        val target = Path(outDir, PathGuard.sanitize(entry.name))
        target.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(target)
    }
}
```

`archivekodec-io` reads the file on demand, so a large ZIP, TAR, 7z or other seekable
archive is listed and read without loading it. A `.tar.gz` is read forward
through its decoder, so read many of its entries with `readEach`, which takes one pass.
`extract` reports progress, stops when its coroutine is cancelled and skips symbolic links by
default. See [Files and extraction](docs/files.md).

### More

[Encrypted archives](docs/encryption.md), [limits](docs/limits.md) and
[custom codecs and formats](docs/extending.md). Java, Swift and JavaScript have their own
pages: [Java](docs/java.md), [Swift](docs/swift.md) and
[JavaScript and TypeScript](docs/javascript.md).

## Formats

- **Codecs, both directions:** DEFLATE, Deflate64, gzip, zlib, bzip2, LZMA, LZMA2, xz, zstd,
  brotli, PPMd, LZ4 and Snappy.
- **Image and e-book codecs:** LZW (PDF, TIFF and GIF), PackBits, PalmDOC and MOBI's HUFF/CDIC,
  in both directions.
- **Archives, read and write:** ZIP and ZIP64, TAR, GNU ar, cpio, 7z, ISO 9660, SquashFS, CAB,
  WIM, XAR, LHA, RPM, Apple disk images (DMG) and HFS+.
- **Archives, read only:** RAR4 and RAR5, and UDF.
- **Apple codecs, both directions:** LZFSE and LZVN.
- **Checksums:** CRC-32, CRC-32C, Adler-32, CRC-64/XZ and xxHash32.
- **Encryption:** WinZip AES and 7z AES read and write, ZipCrypto read, on every target
  with the built-in AES.

[Format support](docs/formats.md) lists what each codec and reader handles, and what it
refuses.

## Platforms

| Family | Targets |
| --- | --- |
| Android, JVM | Android (minSdk 21), `jvm` (Java 8 bytecode) |
| Apple | `iosArm64`, `iosSimulatorArm64`, `iosX64`, `macosArm64`, `tvosArm64`, `tvosSimulatorArm64`, `watchosArm64`, `watchosDeviceArm64`, `watchosSimulatorArm64` |
| Other native | `linuxX64`, `linuxArm64`, `mingwX64`, `androidNativeArm32`, `androidNativeArm64`, `androidNativeX86`, `androidNativeX64` |
| Web | `js` and `wasmJs` (browser and Node), `wasmWasi` (Node) |

The core and `archivekodec-io` build for every target in the table. `archivekodec-crypto`
builds for all of them except `js`, `wasmJs` and `wasmWasi`, and the core reads and writes
encrypted archives on every target without it. In a browser and on WASI the file
source cannot open a file, so read the file into a `ByteArray` there.

## Limits

- An array call, such as `compress(bytes)` or `read(entry)`, must fit its input and its output in
  one `ByteArray` each. For larger data, use the calls that stream: `decompress(source, sink)`,
  `encoder(sink)`, `read(entry, sink)` and the stream writers of ZIP, TAR, ar and cpio.
- A few cases still hold a whole stream or entry in memory, such as raw Snappy.
  [Memory](docs/compression.md#memory) gives the figure for each codec.
- The encoders are not tuned to match the reference tools: [Compression ratios](docs/compression.md#compression-ratios)
  gives the measured sizes. No stream they write declares a window or dictionary above 8 MiB.
- In Swift, link the XCFrameworks from a [GitHub release](docs/swift.md#use-a-release). In
  JavaScript, install `archivekodec` [from npm](docs/javascript.md#install).
- The public API is not frozen. `Codec` and `ArchiveReader` can gain members, so implementing
  them needs an opt-in.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build, the tests and the CI lanes. Open work is
in [GitHub Issues](https://github.com/yuroyami/ArchiveKodec/issues).

## License

Apache-2.0. See [LICENSE](LICENSE).

ArchiveKodec combines implementations of the format specifications with ports of permissively
licensed code. The inflate path is an altered Kotlin translation of Mark Adler's zlib-licensed
`puff`, and the encoder's canonical Huffman codes follow zlib's `trees.c`. PPMd is ported from
the public-domain `Ppmd7.c` and `Ppmd8.c` of Igor Pavlov's LZMA SDK. [NOTICE](NOTICE) and
[reference/REFERENCES.md](reference/REFERENCES.md) record the origins and licenses.

RAR archives are read from RARLAB's published format description and, for RAR 1.5 to 2.9
compression and RAR 3.x encryption, from The Unarchiver's XADMaster (used with its copyright
holders' permission), not from UnRAR source. ArchiveKodec will never create RAR archives.

Part of the Kite family: [KiteCore](https://github.com/yuroyami/KiteCore),
[KitePDF](https://github.com/yuroyami/KitePDF),
[ImageKodec](https://github.com/yuroyami/ImageKodec),
[KiteAudio](https://github.com/yuroyami/KiteAudio),
[KiteQR](https://github.com/yuroyami/KiteQR).
