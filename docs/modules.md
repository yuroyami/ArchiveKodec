# Choosing modules

ArchiveKodec ships as one umbrella artifact, `archivekodec`, and the smaller artifacts it is
built from. The umbrella brings everything and is the simple choice. An app that needs one
codec or one format can depend on that module alone and ship less. Every module is released
under one version; use the BOM (see [Install](index.md#keeping-the-modules-at-one-version)) to
keep them together.

## By job

| Job | Depend on |
|---|---|
| Everything: open any archive, every codec, the `ArchiveKodec` facade | `archivekodec` |
| Files on disk: a file source, `extract`, `extractTo`, kotlinx-io adapters | `archivekodec-io`, with the modules you read |
| gzip, zlib or raw DEFLATE only (an image or PDF decoder) | `archivekodec-flate` |
| ZIP files, read and written, with WinZip AES | `archivekodec-zip` |
| TAR, ar or cpio | `archivekodec-unix`, plus the codec of a compressed TAR (`flate`, `zstd`, `lzma`, `bzip2`) |
| 7z | `archivekodec-sevenzip` (LZMA and LZMA2 included), plus `bzip2`, `ppmd`, `zstd` or `flate` for other coders |
| RAR | `archivekodec-rar` |
| Zstandard | `archivekodec-zstd` |
| xz, LZMA or lzip | `archivekodec-lzma` |
| bzip2 | `archivekodec-bzip2` |
| Brotli decoding, or encoding at qualities 0 and 1 | `archivekodec-brotli` |
| Brotli at qualities 2 to 11 | `archivekodec-brotli-encoder` |
| LZ4, Snappy or LZO | `archivekodec-fast` |
| TIFF, PDF and GIF codecs: LZW, PackBits, PalmDoc | `archivekodec-document` |
| Disk images: ISO 9660 and UDF, SquashFS, DMG, WIM, CAB | `archivekodec-iso`, `-squashfs`, `-dmg`, `-cab-wim` |
| Packages: RPM, XAR (.pkg), LHA | `archivekodec-rpm`, `-xar`, `-lha` |
| The platform's AES, faster for large encrypted archives (JVM, Android, Apple) | `archivekodec-crypto`, added to any of the above |
| Several entries or blocks at once on many cores | `archivekodec-parallel` |
| Node's zlib and brotli from Kotlin/JS | `archivekodec-accel-node` |
| The system libz on Apple platforms (DEFLATE, zlib, gzip) | `archivekodec-accel-apple` |

A module brings the modules it needs: `archivekodec-zip` brings `flate`, `archive-api`,
`crypto-builtin` and `base`. A format module reads only the methods of its own modules. A ZIP
member compressed with zstd, say, needs `archivekodec-zstd` added and its registrar passed:

```kotlin
val reader = ZipReader(source, ArchiveOpenOptions { codecs = ZstdCodecs.register(ZipReader.METHODS) })
```

The error for a missing method names the module to add and the registrar to call.

## Every module

| Module | What it holds | Uses |
|---|---|---|
| `archivekodec-base` | The codec contracts, registries, checksums, limits, path checks, exceptions, the crypto API | — |
| `archivekodec-flate` | DEFLATE, Deflate64, gzip, zlib | base |
| `archivekodec-archive-api` | The archive reader contract, entries, sources, format descriptors | base |
| `archivekodec-unix` | TAR, ar, cpio | archive-api |
| `archivekodec-document` | LZW, PackBits, PalmDoc, MOBI HUFF/CDIC | base |
| `archivekodec-brotli` | Brotli decode; encode at qualities 0 and 1 | base, flate |
| `archivekodec-brotli-encoder` | Brotli encode at qualities 2 to 11 | brotli |
| `archivekodec-zstd` | Zstandard | base |
| `archivekodec-bzip2` | bzip2 | base |
| `archivekodec-ppmd` | PPMd H and I | base |
| `archivekodec-lzma` | LZMA, LZMA2, xz, lzip, BCJ and delta filters | base |
| `archivekodec-fast` | LZ4, Snappy, LZO1X and lzop | base |
| `archivekodec-lzfse` | LZFSE and LZVN | base |
| `archivekodec-crypto-builtin` | The built-in AES, HMAC, PBKDF2 and secure random | base |
| `archivekodec-zip` | ZIP | archive-api, flate, crypto-builtin |
| `archivekodec-sevenzip` | 7z | archive-api, lzma, crypto-builtin |
| `archivekodec-rar` | RAR4 and RAR5, read only | archive-api, ppmd, crypto-builtin |
| `archivekodec-iso` | ISO 9660 and UDF | archive-api, flate |
| `archivekodec-cab-wim` | CAB and WIM | archive-api, flate |
| `archivekodec-squashfs` | SquashFS 4 | archive-api, flate, lzma, fast, zstd |
| `archivekodec-xar` | XAR and .pkg | archive-api, flate, bzip2, lzma, lzfse |
| `archivekodec-lha` | LHA and LZH | archive-api |
| `archivekodec-rpm` | RPM | archive-api, unix, flate, bzip2, lzma, zstd |
| `archivekodec-dmg` | DMG and HFS+ | archive-api, flate, bzip2, lzma, lzfse |
| `archivekodec` | The umbrella: every module above, `ArchiveKodec`, `Codecs.REGISTRY`, `Formats.REGISTRY` | all of the above |
| `archivekodec-io` | Files, `extract`, `extractTo`, `archive`, kotlinx-io | archive-api |
| `archivekodec-crypto` | The platform's AES | base |
| `archivekodec-parallel` | Parallel codecs and archives | base, archive-api, kotlinx-coroutines |
| `archivekodec-accel-node` | Node's zlib and brotli (Kotlin/JS only) | flate, brotli-encoder |
| `archivekodec-accel-apple` | The system libz (Apple platforms only) | flate |

## What a module costs

The size probes measure what an app pays for a use of the library, after each platform's
shrinker removes what it does not reach ([size-probes/README.md](https://github.com/yuroyami/ArchiveKodec/blob/main/size-probes/README.md)).
In bytes:

| Probe | JVM, R8 dex | JS, esbuild gzip | wasmJs, wasm-opt -Oz | linuxX64, stripped |
|---|---:|---:|---:|---:|
| `ArchiveKodec.VERSION` only | 844 | 2,081 | 15,555 | 386,344 |
| `Zlib.decompress` | 23,788 | 14,173 | 33,891 | 447,016 |
| `ZipReader` on stored and DEFLATE entries | 92,652 | 59,523 | 191,088 | 866,856 |
| The same, from `archivekodec-zip` alone | 92,660 | 59,523 | 191,091 | 866,888 |
| Every codec and `ArchiveKodec.open` | 732,124 | 516,180 | 1,269,243 | 4,219,600 |

With a shrinker (R8, esbuild, the Kotlin/Native linker), depending on the umbrella costs no
more than depending on one module: only what is called is kept. The smaller modules matter
where nothing shrinks: a plain JVM class path, an Android debug build, and the download a
build tool makes. On a plain JVM, a program that only inflates loads classes from
`archivekodec-base` and `archivekodec-flate` and no others; the size probes check this.
