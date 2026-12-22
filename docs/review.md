# Security review package

This page is for the independent security review of ArchiveKodec. It gives a
reviewer the threat model, the trust boundaries, how the limits are enforced, the
cryptography, and the parsers in order of risk. Findings go to the private advisory channel
in [SECURITY.md](https://github.com/yuroyami/ArchiveKodec/blob/main/SECURITY.md), or to issues
once they are fixed.

## Threat model

ArchiveKodec decodes compressed streams and reads archives in the caller's process, on the
JVM, Android, Kotlin/Native, JavaScript and Wasm. It has no native code, no reflection over
input, and no dependency beyond the Kotlin standard library in the core.

The attacker controls the bytes of a stream or archive, and through them every header field,
size, offset, name and nesting. The attacker may also choose the password-protected content,
but not the password. The library promises (SECURITY.md, "What counts"):

1. **Limits hold.** No call returns, or allocates, more than the caller's `ArchiveLimits`
   allow: output size, compression ratio, entry count, segment count and decoder memory.
2. **Failures are exceptions.** Malformed input ends in an `ArchiveException`. Any other
   exception, a crash, a hang or a stack overflow is a bug.
3. **Names are checked.** Listings refuse unsafe names by default, and `extract` in
   `archivekodec-io` never writes outside its destination or through a symbolic link.
4. **Integrity checks run.** A stored CRC, checksum or authentication code that does not match
   fails the read.

Out of scope: slow but bounded work within the limits a caller allowed, limits the caller
raised or disabled, nested archives (the library never opens an archive inside another by
itself), and the strength of algorithms a format prescribes (ZipCrypto, RAR 2.0 encryption).

## Trust boundaries

| Input | Trusted? | Where it is checked |
| --- | --- | --- |
| Archive and stream bytes | No | Every reader and decoder |
| `ArchiveLimits`, `ArchiveOpenOptions` | Yes, the caller's | Validated when built (no negative limits) |
| Passwords | Yes, the caller's | Wiped from the arrays the library made after use |
| Paths given to `extract` | The destination is the caller's; entry names are not | `PathGuard`, `extract` |
| `CodecRegistry`, `FormatRegistry` contents | Yes, the caller's | Third-party codecs are the caller's code |
| `RandomAccessSource`, `ByteSource` | The caller's object; its bytes are untrusted | Readers check every offset against the source's size |

## How the limits are enforced

`ArchiveLimits` (`archivekodec-base/.../security/ArchiveLimits.kt`) carries the ceilings:

- **Output and ratio.** A decoder checks the running total against `maxUncompressedBytes`, and
  against `maxCompressionRatio` times the input read so far, as it writes. Readers check each
  entry's declared size before decoding it, and again as the data arrives. An
  `ExtractionBudget` caps the total across the entries of one archive.
- **Decoder memory.** A decoder works out from the header the memory it will hold (window,
  dictionary, model, block, tables) and calls `checkDecoderMemory` before allocating it.
  Whole-array outputs are bounded by the output limits instead.
- **Counts.** `maxEntries` bounds listings, and `maxSegments` the extents, chunks, volumes and
  runs a reader follows for one entry.
- **Structure.** Readers reject what they can detect: overlapping ZIP members, directory loops
  in ISO, UDF, SquashFS, WIM and HFS+, cycles in 7z coder graphs, references out of range.
  What they cannot detect is bounded by the counts and sizes above.

A violation throws `DecompressionBombException` (a subclass of `ArchiveException`) before the
memory is allocated or the output returned. `docs/limits.md` documents each limit for users.

## Cryptography

| Use | Code | Source and tests |
| --- | --- | --- |
| AES (WinZip AES, 7z AES, RAR 3 and 5) | `archivekodec-crypto-builtin/.../ConstantTimeAes.kt` | Ported from BearSSL's bitsliced `aes_ct` (MIT): no table lookups and no branches on key or data. FIPS 197 appendix C and SP 800-38A CBC vectors in `BuiltInCryptoProviderTest` |
| The JVM and Android path | `archivekodec-crypto-builtin/.../PlatformCrypto.jvm.kt` | `javax.crypto`; the same tests run on it and on the Kotlin code |
| HMAC (WinZip AES, RAR 5) | `archivekodec-crypto-builtin/.../KotlinHasher.kt` | RFC 2202 and RFC 4231 vectors; agreement with the table-driven reference at block boundaries |
| PBKDF2 | `archivekodec-base/.../CryptoProvider.kt` | RFC 6070 and RFC 7914 vectors |
| SHA-1, SHA-256 | `archivekodec-base/.../checksum/` | `ShaTest`, FIPS 180 vectors |
| Random bytes | `secureRandomBytes` per platform | The operating system's CSPRNG on each platform |
| Platform provider | `archivekodec-crypto` (cryptography-kotlin) | Optional; same tests through `CryptoProvider` |

WinZip AES checks the password verifier and the HMAC before returning data; 7z AES has no
authentication code, so a wrong password shows as a decoding error and is reported as a
password error. Questions for the review: the constant-time claims on each platform (JavaScript
engines make none), key and password wiping, and the 7z key cache (`SevenZipAes.KeyCache`).

## Parsers by risk

Ordered by the size of the attack surface: how much state a header controls, and how much
code it reaches. Each is fuzzed by its own target (`python3 scripts/fuzz.py list`).

1. **RAR** (`archivekodec-rar`): RAR 1.5 to 5, solid streams, the RAR 3 VM filters, PPMd,
   encryption, volumes. It is built from RARLAB's published format description, libarchive's
   RAR4 reader (BSD-2) and XADMaster's decoders (LGPL-2.1, ported with permission), never from
   UnRAR (see `reference/REFERENCES.md`).
2. **7z** (`archivekodec-sevenzip`): coder graphs, BCJ2, filter chains, AES, encoded headers.
3. **ZIP** (`archivekodec-zip`): ZIP64, overlapping members, data descriptors, the legacy
   methods (shrink, reduce, implode), ZipCrypto and WinZip AES.
4. **DMG and HFS+** (`archivekodec-dmg`): property-list XML, UDIF chunks, B-trees, extents.
5. **ISO 9660 and UDF** (`archivekodec-iso`): directory trees, Rock Ridge and Joliet, UDF
   partitions and allocation descriptors, zisofs.
6. **SquashFS, WIM, CAB** (`archivekodec-squashfs`, `archivekodec-cab-wim`): inode and
   directory tables, LZMS, LZX, Quantum, multi-cabinet sets.
7. **XAR, RPM, LHA** and the Unix archives (TAR with pax and sparse files, cpio, ar).
8. **Codecs**: brotli, zstd, LZMA and xz, PPMd, bzip2, DEFLATE and Deflate64, LZ4, LZO, Snappy,
   LZFSE and LZVN, LZX, XPRESS, LZNT1, LZW, PackBits and the document codecs.

## Evidence

- Fuzzing: `fuzz/` (Jazzer harnesses), the nightly workflow over every target, the
  pull-request smoke run, and `fuzz/oss-fuzz/` for OSS-Fuzz. Fixed findings are kept as
  fixtures under `archivekodec/testResources@jvm/fuzz-regressions/` and run on every platform.
- Limits: `DecoderMemoryTest`, `WindowBoundTest`, the `*Limits*` and `*Bomb*` tests, and the
  structure tests (`StructureLoopTest`, `TimeBoundTest`).
- Interoperability: each format is read against files from the reference tools and written
  for them (`*InteropTest`).
- Supply chain: provenance attestations, a CycloneDX SBOM and a reproducible-build check on
  every release (SECURITY.md, "Verify a release").
