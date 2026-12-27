<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="ArchiveKodec, archives and compression in pure Kotlin for Kotlin Multiplatform. ZIP, 7z, TAR, gzip, xz, zstd, brotli and more. Targets: Android, iOS, macOS, JVM, Linux, Windows, JS and Wasm. The Gradle line is implementation(&quot;io.github.yuroyami:archivekodec:1.0.0-beta01&quot;).">
  </picture>
</p>

<p align="center">
  An archive and compression library for Kotlin Multiplatform, written in pure Kotlin.<br>
  It opens, extracts and creates archives from <code>commonMain</code>, with the same code on every platform.
</p>

<p align="center">
  <sub>AI tools wrote much of the code, tests and documentation in this project, under the
  direction and review of its author.</sub>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.yuroyami/archivekodec"><img src="https://img.shields.io/maven-central/v/io.github.yuroyami/archivekodec?label=Maven%20Central" alt="Maven Central"></a>
  <a href="https://yuroyami.github.io/ArchiveKodec/"><img src="https://img.shields.io/badge/docs-yuroyami.github.io-1f6feb" alt="Docs"></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin 2.5.0"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue" alt="License: Apache-2.0"></a>
</p>

<p align="center">
  <b><a href="https://yuroyami.github.io/ArchiveKodec/">Documentation</a></b> ·
  <a href="https://yuroyami.github.io/ArchiveKodec/api/">API reference</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

## Why ArchiveKodec

`java.util.zip` exists only on the JVM and Android. For iOS and the web, a shared project usually adds native code and a
JavaScript library. ArchiveKodec does the same work in common Kotlin, so there is one library and one code path.

- **Open** an archive without knowing its format
- **Extract** to a folder, with protection against unsafe file names
- **Create** archives, from memory or from a folder
- **Compress** with gzip, zstd, xz, brotli and more
- **Protect** ZIP and 7z files with a password and AES
- **Set limits** on size and memory, for files that you do not trust

## Install

```kotlin
commonMain.dependencies {
    implementation("io.github.yuroyami:archivekodec:1.0.0-beta01")
    implementation("io.github.yuroyami:archivekodec-io:1.0.0-beta01") // optional, for files on disk
}
```

The first artifact works on bytes in memory and depends only on the Kotlin standard library. If you need one format only,
[a smaller artifact](docs/modules.md) can be enough. [Install](docs/index.md#install) covers Maven, the Kotlin Toolchain
and the versions of Kotlin, Java and Android that you need.

## Read an archive

```kotlin
ArchiveKodec.open(bytes).use { archive ->
    for (entry in archive.entries()) {
        if (entry.isDirectory) continue
        val content = archive.read(entry)
        println("${entry.name}: ${content.size} bytes")
    }
}
```

`open` finds the format by itself. It also opens a `.tar.gz` or a `.tar.xz` in one call.

An entry name comes from the archive, so it can be unsafe, such as `../../etc/passwd`. To save files, use `extractTo`
below, or [make each name safe](docs/entry-names.md) first.

## Extract to a folder

```kotlin
ArchiveKodec.open(bytes).use { archive ->
    archive.extractTo("photos")
}
```

The folder has to exist. `extractTo` never writes outside it, and it stops with an error when a file is already there. It
is a `suspend` function from `archivekodec-io`. For a large archive,
[open the file itself](docs/files.md#open-a-file), so that it does not have to fit in memory.

## Create a ZIP

```kotlin
val zip = ZipWriter.write(
    listOf(
        EntrySpec.file("notes.txt", "Hello".encodeToByteArray()),
        EntrySpec.file("photo.jpg", photo),
    ),
)
```

The other formats have writers with the same shape. [Writing archives](docs/writing.md) also shows how to pack a whole
folder.

## Compress bytes

```kotlin
val packed = Codecs.GZIP.compress(bytes)
val original = ArchiveKodec.decompress(packed)
```

`decompress` finds the format by itself for gzip, zstd, xz, bzip2 and most others. For brotli, raw DEFLATE and other data
without a signature, call the codec, such as `Codecs.BROTLI.decompress(packed)`.

## Formats

| | Formats |
| --- | --- |
| **Archives** | ZIP, 7z, TAR, CAB, LHA, cpio, ar, XAR, RPM |
| **Disk images** | ISO 9660, DMG, WIM, SquashFS, HFS+ |
| **Read only** | RAR, UDF |
| **Compression** | gzip, zlib, DEFLATE, zstd, xz, LZMA, bzip2, brotli, LZ4, Snappy, PPMd, LZFSE and more |

[Format support](docs/formats.md) lists what works in each format, and what does not.

## Guides

| I want to | Read |
| --- | --- |
| Pick a smaller artifact | [Choosing modules](docs/modules.md) |
| Open, list and read archives | [Reading archives](docs/reading.md) |
| Work with files and folders on disk | [Files and extraction](docs/files.md) |
| Create an archive, or edit a ZIP | [Writing archives](docs/writing.md) |
| Choose a codec and its level | [Compression](docs/compression.md) |
| Open or create a file with a password | [Encrypted archives](docs/encryption.md) |
| Handle files that I do not trust | [Limits](docs/limits.md) |
| Move from another library | [Coming from another library](docs/migrating.md) |
| Use it without Kotlin | [Java](docs/java.md), [Swift](docs/swift.md), [JavaScript and TypeScript](docs/javascript.md) |

## Good to know

- This is a beta of 1.0, so the API can still change.
- A browser and WASI have no files that the library can open. Give it the bytes there.
- A call that takes or returns a `ByteArray` holds all of the data in memory. The guides show the calls that stream.
- The library reads RAR archives and will never create them.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build and the tests. Bugs and missing features are in the
[issues](https://github.com/yuroyami/ArchiveKodec/issues). For a security problem, read [SECURITY.md](SECURITY.md).

## License

ArchiveKodec is Apache-2.0. Some parts are translations of code with other permissive licenses, and the RAR support does
not come from UnRAR source. [NOTICE](NOTICE) lists every part.

Part of the Kite family: [KitePDF](https://github.com/yuroyami/KitePDF),
[ImageKodec](https://github.com/yuroyami/ImageKodec) and
[KiteAudio](https://github.com/yuroyami/KiteAudio).
