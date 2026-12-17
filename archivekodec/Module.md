# Module archivekodec

Compression codecs, archive readers and writers, and checksums, in pure common Kotlin.

The codecs are DEFLATE, Deflate64, gzip, zlib, bzip2, LZMA, LZMA2, xz, zstd, brotli, PPMd,
LZ4 and Snappy, behind one `Codec` interface. `ArchiveReader` reads ZIP and ZIP64, TAR, ar,
cpio, 7z, RAR, ISO 9660, CAB, WIM, SquashFS, XAR, LHA, RPM, DMG and HFS+, and writers exist for
ZIP, TAR, ar and cpio. Apple's LZFSE and LZVN decode.
The module also has CRC-32, CRC-32C, Adler-32, CRC-64/XZ and xxHash32, a format sniffer and
the `ArchiveLimits` checks. It does no file I/O and depends on `kotlin-stdlib` only.

Some of this now lives in modules of its own, which this one depends on and exports, so a
dependency on `archivekodec` sees all of it: `archivekodec-base` (the contracts, checksums,
limits and exceptions), `archivekodec-flate` (DEFLATE, gzip, zlib), `archivekodec-archive-api`
(the reader contract and format registries), `archivekodec-unix` (TAR, ar, cpio), and one module
for each codec family: `archivekodec-document` (LZW, PackBits, PalmDoc, HUFF/CDIC),
`archivekodec-brotli` (with `archivekodec-brotli-encoder` for qualities 2 to 11), `archivekodec-zstd`, `archivekodec-bzip2`, `archivekodec-ppmd`,
`archivekodec-lzma` (LZMA, LZMA2, xz, lzip), `archivekodec-fast` (LZ4, Snappy, LZO) and
`archivekodec-lzfse` (LZFSE and LZVN, decode only), and one
module for each archive format: `archivekodec-zip`, `archivekodec-sevenzip`, `archivekodec-rar`,
`archivekodec-iso`, `archivekodec-cab-wim`, `archivekodec-squashfs`, `archivekodec-xar`,
`archivekodec-lha`, `archivekodec-rpm` and `archivekodec-dmg` (DMG and HFS+), with
`archivekodec-crypto-builtin` for their AES. This module keeps the facade: `ArchiveKodec`,
`Codecs`, `Formats`, the sniffer and the layered readers. A consumer that needs only some of
those can depend on them alone.

ZIP reads ZipCrypto and WinZip AES and writes WinZip AES, and the 7z reader decrypts AES-256.
`BuiltInCryptoProvider` supplies the AES on every target: a constant-time port of BearSSL's
AES, with HMAC-SHA1, PBKDF2 and the operating system's secure random generator.

Builds for Android, JVM, JS, wasmJs, wasmWasi, iOS, macOS (arm64), tvOS, watchOS, Linux,
mingwX64 and androidNative. `archivekodec-io` shares this target list.
