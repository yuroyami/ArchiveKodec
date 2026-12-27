<div class="kite-hero" markdown>

# ArchiveKodec

Compression and archive formats in pure Kotlin, for Kotlin Multiplatform. Gunzip a buffer or
read a ZIP on iOS and in the browser, as well as on the JVM, from one shared codebase.

<div class="kite-hero-actions" markdown>
[Get started](#install){ .kite-primary }
[API reference](api/)
[GitHub](https://github.com/yuroyami/ArchiveKodec)
</div>

</div>

`java.util.zip` exists on the JVM and Android and nowhere else, so a multiplatform project
that reads archives usually adds a cinterop binding on iOS and a JavaScript shim on the web.
ArchiveKodec implements the formats in common Kotlin instead, with no JNI, no cinterop and no
native binary. The core artifact depends on `kotlin-stdlib` and nothing else.

## Install

| Artifact | Coordinates | What it adds |
| --- | --- | --- |
| Core | `io.github.yuroyami:archivekodec:1.0.0-beta01` | Codecs, archive readers and writers, checksums, the sniffer and the limits |
| Files | `io.github.yuroyami:archivekodec-io:1.0.0-beta01` | A file source, `extract` and kotlinx-io adapters |
| Crypto | `io.github.yuroyami:archivekodec-crypto:1.0.0-beta01` | Optional: the platform's AES, faster for large encrypted archives |

From 1.0.0-beta01 the core is built from smaller artifacts, which it depends on and exports:
`archivekodec-base`, `archivekodec-flate` (DEFLATE, gzip, zlib), `archivekodec-archive-api`,
`archivekodec-unix` (TAR, ar, cpio), `archivekodec-document` (LZW, PackBits, PalmDoc,
HUFF/CDIC), `archivekodec-brotli` (the decoder and qualities 0 and 1),
`archivekodec-brotli-encoder` (brotli qualities 2 to 11), `archivekodec-zstd`, `archivekodec-bzip2`, `archivekodec-ppmd`,
`archivekodec-lzma` (LZMA, LZMA2, xz, lzip), `archivekodec-fast` (LZ4, Snappy, LZO),
`archivekodec-crypto-builtin` (the built-in AES), `archivekodec-zip`, `archivekodec-sevenzip`,
`archivekodec-rar`, `archivekodec-iso`, `archivekodec-cab-wim`, `archivekodec-squashfs`,
`archivekodec-lzfse` (LZFSE and LZVN), `archivekodec-xar`, `archivekodec-lha`,
`archivekodec-rpm` and `archivekodec-dmg` (DMG and HFS+). The
core keeps the facade. Depending on the core still brings everything. An app that
needs only gzip, say, can depend on `archivekodec-flate` alone.

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.yuroyami:archivekodec:1.0.0-beta01")
            implementation("io.github.yuroyami:archivekodec-io:1.0.0-beta01")
        }
        // Optional: the platform's AES. archivekodec-crypto has no JS or Wasm build.
        jvmMain.dependencies {
            implementation("io.github.yuroyami:archivekodec-crypto:1.0.0-beta01")
        }
    }
}
```

A [Kotlin Toolchain](https://github.com/JetBrains/kotlin-toolchain) project lists the same
coordinates in its `module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:archivekodec:1.0.0-beta01
  - io.github.yuroyami:archivekodec-io:1.0.0-beta01
```

A JVM or Android project that is not multiplatform uses the same coordinates, and Gradle picks
the platform variant. Maven does not read Gradle module metadata, so a Maven project depends on
the platform artifact (`archivekodec-io-jvm` for the files module):

```xml
<dependency>
  <groupId>io.github.yuroyami</groupId>
  <artifactId>archivekodec-jvm</artifactId>
  <version>1.0.0-beta01</version>
</dependency>
```

### Keeping the modules at one version

Every module is released together, under one version, and each asks for its siblings at that
version. From 1.0.0-beta01, `io.github.yuroyami:archivekodec-bom` pins all of
them, platform artifacts included. Gradle resolves a mix upward on its own: a build that asks for
an older `archivekodec-zstd` beside a newer `archivekodec` gets the newer `archivekodec-zstd`.
A version catalog keeps the version in one place:

```toml
# gradle/libs.versions.toml
[versions]
archivekodec = "1.0.0-beta01"

[libraries]
archivekodec-bom = { module = "io.github.yuroyami:archivekodec-bom", version.ref = "archivekodec" }
archivekodec-zip = { module = "io.github.yuroyami:archivekodec-zip" }
archivekodec-zstd = { module = "io.github.yuroyami:archivekodec-zstd" }
```

```kotlin
dependencies {
    implementation(platform(libs.archivekodec.bom))
    implementation(libs.archivekodec.zip)
    implementation(libs.archivekodec.zstd)
}
```

Maven takes the version nearest the project, so a module named with an older version would
win over the version the others need. Import the BOM and name the modules without versions, and
add the enforcer's `requireUpperBoundDeps` rule to fail a build that mixes them:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.yuroyami</groupId>
      <artifactId>archivekodec-bom</artifactId>
      <version>1.0.0-beta01</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>io.github.yuroyami</groupId>
    <artifactId>archivekodec-zip-jvm</artifactId>
  </dependency>
</dependencies>
```

CI checks all of this against a local publication of every module (`integration-tests/versions`).

The requirements:

- A Kotlin Multiplatform project needs Kotlin 2.5.0 or newer in Gradle, or the Kotlin Toolchain 0.15.0 or
  newer. The libraries use the Kotlin Archive format (KAR): one file holds the common code and every JS, Wasm
  and native platform. Older versions cannot read it.
- A project for the JVM or Android alone needs Kotlin 2.4 or newer. Those platforms have artifacts of their own,
  such as `archivekodec-jvm`. The libraries are compiled at language and API version 2.2, but they
  depend on the Kotlin standard library of the compiler that builds them, 2.5.0, and a compiler
  reads the metadata of at most one minor version past its own. CI compiles a consumer of the
  umbrella and one of `archivekodec-io` with Kotlin 2.4.0 (`integration-tests/versions`).
- Java 8 or newer on the JVM.
- Android minSdk 21 or newer.

0.1.0 is on Maven Central under the older name `io.github.yuroyami:kitearchive:0.1.0`.

## A first example

```kotlin
val gz = Codecs.GZIP.compress("hello".encodeToByteArray())
val back = ArchiveKodec.decompress(gz) // detects gzip

val zipBytes = ZipWriter.write(listOf(EntrySpec.file("hello.txt", back)))

ArchiveKodec.open(zipBytes).use { reader ->
    for (entry in reader.entries()) {
        if (PathGuard.isRootDirectory(entry)) continue
        val content = reader.read(entry)
        println("${PathGuard.sanitize(entry.name)}: ${content.size} bytes")
    }
}
```

## Guides

- [Compression](compression.md): codecs, encoder options, gzip headers and checksums.
- [Reading archives](reading.md): opening, listing, reading, closing and errors.
- [Entry names and Zip-Slip](entry-names.md): the name check, safe output paths and links.
- [Encrypted archives](encryption.md): WinZip AES, ZipCrypto and 7z AES.
- [Writing archives](writing.md): ZIP, TAR, ar and cpio.
- [Files and extraction](files.md): the file source, `extract` and kotlinx-io.
- [Custom codecs and formats](extending.md): registries and your own readers.

From other languages: [Java](java.md), [Swift](swift.md) and
[JavaScript and TypeScript](javascript.md).

## Reference

- [Format support](formats.md): what each codec and reader handles, and the sniffer.
- [Limits](limits.md): the settings that bound memory and output.
- [Benchmarks](benchmarks.md): the benchmark harness and its baseline.

## Targets

| Family | Targets |
| --- | --- |
| Android, JVM | Android (minSdk 21), `jvm` (Java 8 bytecode) |
| Apple | `iosArm64`, `iosSimulatorArm64`, `iosX64`, `macosArm64`, `tvosArm64`, `tvosSimulatorArm64`, `watchosArm64`, `watchosDeviceArm64`, `watchosSimulatorArm64` |
| Other native | `linuxX64`, `linuxArm64`, `mingwX64`, `androidNativeArm32`, `androidNativeArm64`, `androidNativeX86`, `androidNativeX64` |
| Web | `js` and `wasmJs` (browser and Node), `wasmWasi` (Node) |

The core and `archivekodec-io` build for every target in the table. `archivekodec-crypto` builds for
all of them except `js`, `wasmJs` and `wasmWasi`. The core reads and writes encrypted archives on every
target without it. In a browser and on WASI the file source cannot open a file, so read the file into a
`ByteArray` there.
