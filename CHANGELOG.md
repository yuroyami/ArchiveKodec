# Changelog

## 1.0.0 - unreleased

## 1.0.0-beta01 - 2026-12-26

### Check this when you update

- **Readers no longer refuse unsafe entry names by default.** In 0.2.0, an archive with a name such as `../outside` failed when a reader listed it. Now the reader lists the entry, and code that relied on the old default still compiles. (#281)
  - `extractTo` still checks every name, so code that extracts with it needs no change.
  - Code that writes entries to disk itself must use `ArchiveEntry.safePath`, which is null for an unsafe name. Never use `ArchiveEntry.name` as a path.
  - To refuse the whole archive as before, open it with `ArchiveOpenOptions { rejectUnsafeNames = true }`. The setting moved there from `ArchiveLimits`.

### API changes

- One way to describe an entry to write: `EntrySpec`. `FileSpec`, its format variants and `ArchiveWriteOptions` are gone. Every writer has `write(entries, options)` and `write(entries, sink, options)`, with one options class per format, such as `ZipWriteOptions` and `TarWriteOptions`. (#303)
- `ArchiveWriter` takes one entry at a time with `put` and `finish`, and the stream writers of ZIP, TAR, ar and cpio implement it. `CompressedArchiveWriter` adds a compression layer. (#303)
- Encrypted ZIP archives can be written to a stream, through `ZipWriteOptions.encryption`. (#304)
- `ArchiveReader.open(entry)` and `Decoder.source(input)` return a `ByteSource`, for a parser that reads piece by piece. Most codecs decode on demand. ZIP members stream, encrypted ones too. (#302)
- `ArchiveKodec.open` takes one options object, which holds the format, the limits, the password and the volumes. The overloads per setting and the codec shortcuts such as `ArchiveKodec.gzip` are gone; use `Codecs.GZIP`. (#305, #316)
- `CryptoProvider` gives reusable ciphers and MACs from a key, instead of one-shot calls. The default provider runs `javax.crypto` on the JVM and Android. `KotlinCryptoProvider` is the constant-time Kotlin code on every platform. (#306, #339)
- `archivekodec-io` and `archivekodec-crypto` no longer depend on every format and codec. `archive(folder, ...)` takes a function that makes the writer. (#307)
- `maxUncompressedBytes` limits the output of one call, on every path, and its default is 16 GiB. `extractTo` has a budget of 16 GiB for all files together. (#308)
- `maxCompressionRatio` is off by default, because runs of one byte pass any fixed ratio. (#273)
- `EncoderSession` is a `ByteSink` and can be closed. (#309)
- Damaged data throws `ArchiveFormatException` from every codec. (#310)
- Codecs with decoder settings have a function named `decoder(...)`. (#311)
- `CodecRegistry` has one table of container methods, with no special case for ZIP. (#312)
- `extractTo` can replace existing files, and a failure carries the report of what was done. It keeps the permission bits and the file times by default. (#283, #313)
- `Hasher` and `AesKey` refuse a range outside the array with `IllegalArgumentException`, in every provider, and Swift gets it as an error. (#306)
- The npm package takes and returns `Uint8Array`, and its `level` works for each codec that has levels. (#314)
- `IsoWriter` writes several boot entries, for example BIOS and UEFI. (#315)
- `extractTo`, `extract` and `archive` run on an IO dispatcher and do not block the caller's thread. (#317)
- `ArchiveFormat` names are lower case, and `open` accepts the name `7z`. (#286)

### Fixes

- A streamed LZMA decode works past 2 GiB of output. (#274)
- `archive()` no longer deletes an existing target file that it cannot open. (#275)
- XAR: the table of contents is checked against `maxDecoderMemory` while it is parsed. A 15.6 KB file used over 512 MB. (#276)
- 7z and solid RAR: the output limit covers the wanted file, not the files before it. Skipped data has its own check. (#277, #278)
- TAR: a link header with a nonzero size no longer hides the members after it. The forward readers read sparse members, and all TAR readers share the size limits of pax records and long names. (#279, #328, #343)
- ar: a damaged header fails the listing instead of ending it early. (#280)
- One unusual entry name no longer makes an archive unreadable. Extraction still checks every name, and `rejectUnsafeNames` checks them on open. (#281)
- A backslash in a Unix file name stays part of the name on extraction. (#282)
- zstd frames never start with a block that zstd 1.4.3 and older reject. (#284)
- The gzip codec refuses zlib data from an array, as it does from a source. (#285)
- The 7z writer accepts `EntrySpec.method = ZSTD`. (#287)
- ISO: long Rock Ridge names keep all their characters, and files with an extended attribute record read the right bytes. (#288, #289)
- File errors are `ArchiveIOException` on every platform. (#290, #299)
- Cancelling `ParallelArchives.read` stops its workers at once. (#291)
- `extractTo` with `PromptedPasswords` handles encrypted symbolic links, and asks once per solid block. (#292, #325)
- ZIP: a harmless flag difference between the two headers is accepted, and an empty stored member with a descriptor is listed with size 0. (#293, #294)
- A `ByteSource` that returns 0 fails instead of making a codec loop. (#295)
- Zero padding after a stream is accepted by gzip, xz, bzip2 and lzip alike. (#296)
- Small RPM and 7z headers no longer cost far more memory or time than their size. (#297)
- Listing a split WIM again after a failure no longer leaks open files. (#298)
- SquashFS links and RPM names use the name decoder. (#300)
- Each read wipes its copy of the password. (#301)
- TAR: a hard link stored as `./a` finds the member stored as `a`, and the other way round.
- CAB: the output limit covers the wanted file, not the files before it in its folder. (#277)
- Java can create an `ArchiveTime` from whole seconds alone.

### Speed and memory

- zstd, LZMA2, xz and lzip sessions write one frame, block or member for all input. Before, session output was up to 16.5% larger than the array call's. (#335)
- The zstd and brotli codecs, bzip2, PPMd, LZMA, DEFLATE, LZX, Quantum, RAR and LHA have new inner loops, without 64-bit math on JavaScript or codes read bit by bit. (#329, #330, #332, #333, #334, #336, #337, #338)
- Brotli quality 10 and 11 are about seven times faster on JavaScript. (#330)
- A streaming decode with a large window no longer copies the window every 1 MiB. (#320)
- Reading the entries of a `.tar.gz` in order goes on from the last entry. (#321)
- Files that share compressed data cost one decode with `readEach` and `ParallelArchives`: an initramfs segment, RPM hard links, solid RAR, CAB folders and WIM resources. (#322, #323, #326)
- Listing a ZIP reads only the central directory. The local header is checked on the first read of a member. (#324)
- A read of a small file decodes a 7z or CAB folder up to the end of that file, and keeps only that file. xz blocks with a filter stream. (#327)
- The kotlinx-io adapters stream. (#318)
- LZFSE and LZVN sessions keep up to 1 MiB of input, and a streamed LZVN decode keeps 64 KiB. Both held everything before.
- DMG, ISO and UDF find extents with a binary search, and DMG keeps up to 16 MiB of decoded chunks. (#340)
- ISO names take linear time. `XarWriter` and `RpmWriter` can write to a `RandomAccessSink` with memory that does not grow with the archive. (#341)
- Extraction, reading and listing of many small files allocate less. A 100-byte ZIP member read to a sink took 1.2 MB of buffers before. (#342)

### Earlier changes in this version

- `extractTo` on Windows opens the destination by its extended-length path (`\\?\C:\...`), so files whose full path passes Windows' 260-character limit are written instead of failing with error 3.
- The `.Z` encoder's table starts at 1 Ki slots and doubles while half full, instead of allocating 1 MiB for every input, which made short inputs 30 to 45 times slower. ar listings check the entry ceiling before they decode a GNU long name again.
- Fuzzing reaches the paths that parse untrusted input apart from the whole-array decoders and `read(entry)`: every codec is also decoded streamed from uneven pieces and, when it splits, part by part, each compared with the array result; archives are also read into sinks and through `readEach`; and new `stream zip`, `stream tar` and `stream ar` targets drive `ZipStreamReader`, `TarStreamReader`, `ArStreamReader` and `TarStreamSink`. `SplittableDecoder.decodePart` declares `@Throws` for Java. (#186)
- The libraries are published in the Kotlin Archive format (KAR). One file holds the common code and every JS, Wasm and native platform, instead of one artifact for each platform. A Kotlin Multiplatform project needs Kotlin 2.5.0 or newer in Gradle, or the Kotlin Toolchain 0.15.0 or newer. The artifacts for the JVM and Android stay as they are, such as `archivekodec-jvm`, and a project for those platforms alone can still use Kotlin 2.4. Platform artifacts such as `archivekodec-iosarm64` and `archivekodec-js` are gone, so depend on `archivekodec` instead.
- Kotlin floor corrected: every module needs Kotlin 2.4 or newer, not 2.1. The modules depend on kotlin-stdlib 2.5.0, which a 2.3 compiler refuses and a 2.1 compiler crashes on, and `archivekodec-io` and `archivekodec-parallel` also need kotlinx libraries with 2.3 metadata. CI now compiles and runs a consumer of the umbrella and one of `archivekodec-io` with Kotlin 2.4.0, and a final release refuses pre-release library versions such as kotlinx.coroutines 1.12.0-rc01, which a beta may still use. (#183)
- Every jar and AAR carries `META-INF/LICENSE` and `META-INF/NOTICE`; the npm package carries LICENSE, NOTICE and the README with its licence, description, homepage and repository in `package.json`; and each XCFramework zip holds LICENSE and NOTICE. (#185)
- Release workflow: `Release candidate` runs only from `main` on a commit whose CI `Verification` passed, checks the jars are reproducible, attests the provenance of every jar, AAR, klib, module file, POM, the npm tarball and the XCFramework zips, and attaches the SBOM, the zips' checksums, a `Package.swift` and the licence texts to the pre-release. Staging waits for the owner's approval; npm's install check uses the packed tarball, which `promote` publishes with npm provenance, so a failed candidate no longer uses up its version on npm; and a failed candidate's pre-release is deleted with its Central deployment. The Swift install check covers both XCFrameworks. `Publish` gets the same gate and the `release` environment, and attests the AARs too. (#179, #180, #181, #182, #187)
- `scripts/stage.py` records the Central deployment before it waits for validation, so a failed or slow one is dropped, and its requests time out. The SBOM lists each module's module dependencies, which it missed for the `../` form, and the libraries those libraries depend on, read from their POMs. POMs and the BOM name an `https` SCM connection. The docs build installs hash-pinned packages. (#184, #188, #189, #190)
- `ArchiveException` gains a `(message, offset, entryName, cause)` constructor, the order its subclasses use, and the SPI `Sha1`, `Sha256` and `Sha512.update` default their length to `data.size - offset` like `Checksum.update`. (#217)
- The SPI parts of `Inflate`, `ArchiveEntry.dataOffset`, `ArchiveEntry.slotIn` and `TarWriter.headerRecords` are marked `@ArchiveKodecSpi`, and the throwing ones declare `@Throws` for Java and Swift. (#204)
- io's `extractTo` tests now run against real files on Node and mingwX64, which skipped them, with clean-up that never follows a link; Windows skips only the cases where `extractTo` would make a link. (#203)
- CI's differential job runs the WIM, CAB, ISO/UDF, large-window brotli and LZ4/zstd dictionary interop tests, and the Calibre HUFF/CDIC check no longer claims a feature the CI run never exercises. Seven test marks that named features `features.tsv` lacks now name listed ones, so the compliance check passes again. (#205)
- Docs: the ZipEditor, gzip options and TarStreamSink samples compile and finish their output; the memory table gives real figures for every codec; the format, sniffer, level and module lists match the code; `maxSegments`, `ArchiveOpenOptions` and `FormatRegistry` describe every reader that uses them; every page shows the current version, which CI now checks; `docs/java.md` lists each module's JPMS name; and `docs/api-stability.md` lists the types open to subclassing, the enum-growth rule and the accel modules' ABI exception. (#191, #202, #206 to #216)
- HUFF/CDIC counts the output of nested phrases still being decoded against `maxDecoderMemory`, not only finished ones. The `.Z` encoder's dictionary is an open-addressed `IntArray` table instead of a boxed `HashMap`. (#263, #271)
- LHA reads a level 1 header's extended headers in one piece after walking their chain, instead of copying the header once per extended header, and bounds the extended headers the self-extractor search walks in all. The LhaReader KDoc now says which name fields read `\` as `/`. (#267, #270)
- RAR5 refuses variable-length numbers of 2^63 or more, which read as negative sizes and could hang a listing on a 42-byte file or escape as a non-archive exception. (#262)
- RAR 2.9 bounds all of a member's filter programs together by one program's budget plus 1024 instructions per declared byte, and fails cleanly when the filters are reset while a filter block decodes. Reading a solid RAR member applies the caller's ratio and output limits to the predecessors it decodes. A member's split parts count against `maxSegments`. Hard links and compressed reads find their item through maps built once, not a scan per read. (#264, #265, #266, #268, #269)
- SquashFS listings read an out-of-line xattr value that several names share once, cap one id's names at Linux's 64 KiB, and charge kept link targets and attributes to `maxDecoderMemory`. HFS+ listings share resolved forks and link targets between hard links, refuse a file listed twice, charge kept targets, and catch a looping leaf chain by the nodes it visits rather than the header's node count. DMG listings charge the chunks they decode to probe partitions for HFS+ to `maxUncompressedBytes`, past one chunk. (#247, #248, #249, #251, #252)
- HFS+ no longer folds the OHM, KELVIN and ANGSTROM signs (U+2126, U+212A, U+212B), which Apple keeps as they are, so HfsWriter orders such names as `fsck.hfsplus` expects and accepts them beside the letters they resemble. (#255)
- LZX refuses stored repeated offsets of 2^31 or more, which it read as negative and used to index before its window. CAB listings refuse folders that together declare more data blocks than the file holds, so folders sharing one run no longer multiply into billions of pieces. WIM places files in a solid run by binary search, and reads each link's reparse data once, charging the chunks it expands to `maxUncompressedBytes`. (#246, #250, #253, #254)
- RPM, XAR, ISO 9660 and UDF listings charge the paths, attributes and directories they keep to `maxDecoderMemory`, and check declared counts before allocating, so kilobyte inputs no longer list into gigabytes. UDF parses each file entry's extents once and shares them. The XAR table-of-contents parser no longer scans the rest of the text per declaration or entity. Rock Ridge names and link targets above 4096 characters, a repeated continuation area, and more than 32 of them now fail instead of reading back cut short. (#218, #219, #220, #223, #224, #233)
- XarWriter and IsoWriter refuse paths deeper than 255 components, and XarWriter refuses names, link targets, owners and attribute names that XML cannot carry. IsoWriter resolves hard-link chains without recursion and refuses Rock Ridge text longer than IsoReader reads. (#231, #232, #233)
- Fixed: TAR numeric fields ended at their first NUL or space only for the parsers of other
  tools, so a size like `0000001\0000` hid the next member from ArchiveKodec alone. Unknown
  type flags now list as regular files in every TAR reader, GNU volume labels are skipped, an
  empty pax value deletes its keyword, a member with data and no name fails instead of
  vanishing, and a partial record of zeros ends the archive. (#225, #226, #227, #235)
- Fixed: a global pax path was copied into every later TAR member with no bound; the names
  and metadata a TAR listing keeps are now charged to `maxDecoderMemory`. Hard links find their
  target through a map instead of a scan. (#221, #229)
- Fixed: `TarStreamReader` and `TarStreamSink` gave a symbolic link no data, while `TarReader`
  reads its target; all three give the target now. The TAR writer adds pax records for names,
  link targets and owners that are not ASCII, as GNU tar does. (#234, #230)
- Fixed: ar long names are capped at 64 KiB and decoded once per table offset, and `ArReader`
  caps its name table as `ArStreamReader` does. (#222)
- Fixed: `CpioWriter` looped forever on a hard link to its own name. (#228)
- Fixed: extraction matched its entries to the listing in quadratic time, a RENAME name could
  pass the 255-byte component limit, and `SiblingVolumes` opened a volume name with a drive
  letter or a Windows device name. (#243, #244, #245)
- Fixed: a streamed WinZip AES read authenticated one read of the ciphertext and decrypted
  a second one, so a source that changed between the two released unauthenticated data. The
  bytes it decrypts are now authenticated again before the last piece is released. (#172)
- Fixed: `ZipStreamReader` wrote a stored entry sized by a data descriptor before checking
  the output limit, and read an empty entry's ZIP64 descriptor as the 4-byte layout. (#173,
  #175)
- Fixed: `ZipReader` failed to list an archive whose local extra field ends in zipalign's
  padding; the local copy, which only cross-checks a Unicode name, is now scanned leniently.
  (#174)
- Fixed: readers zeroed the array a password provider returned, so a provider that returned
  the same array twice failed on the second encrypted read. Readers now wipe their own copy.
  (#176)
- Changed: the built-in AES wipes its key schedule after each use (`ConstantTimeAes.clear()`
  is new), HMAC-SHA1 wipes its pad blocks, SHA-1 wipes the block schedule of a key, and
  `CharArray.utf8()` encodes without a `String` copy of the password. An unpaired surrogate
  in a password now encodes as U+FFFD on every platform. (#177)
- Docs: the random source on Apple and Android Native is `arc4random`, 32 bits a call. (#178)
- Fixed: `readPrefix` of exactly an entry's size skipped the reader's size and CRC-32
  checks. (#242)
- Fixed: `PathGuard.resolveLink` let a drive letter through behind `./`, as in
  `./C:/Windows`. (#241)
- Fixed: a 7z BCJ2 coder allocated its declared output before checking it, so a 66-byte
  archive could ask for 2 GiB while listing. The size is now checked against the array bound,
  the ratio limit and what the four input streams can give. (#192)
- Fixed: reading every entry of a non-solid 7z archive took quadratic time in the number of
  folders. (#199)
- Fixed: `SevenZipWriter` wrote a streamed file declared with size 0 as empty even when its
  source held data; it now throws `ArchiveFormatException` as for any other size mismatch. (#200)
- Fixed: the PPMd decoder reported an exception from the caller's sink or source as corrupt
  data, which broke `readPrefix` on ZIP PPMd members and turned a cancelled extraction into a
  failure. Those exceptions now pass through unchanged. (#193)
- Fixed: zstd Huffman weights could overrun their table on a crafted frame. A streamed frame
  with a dictionary keeps the dictionary in its window, refuses a dictionary match after the
  first window as RFC 8878 requires, and a streamed window too large for an array is
  `ArchiveUnsupportedException`. The streaming decoder also reuses one input buffer. (#256,
  #257, #258, #259)
- Fixed: bzip2 allocated its 3.6 MB block table for every concatenated stream, even an empty
  one, and accepted a block that ends after four equal bytes without their run length. (#238,
  #239)
- Fixed: streamed Snappy refused a compressed chunk longer than any encoder writes while the
  array decoder accepted it; both accept it now. SquashFS LZO sizes its output by its input,
  and the streaming `Lz4.frameDecompress` overloads declare `@Throws` for Swift. (#260, #261,
  #201)
- Fixed: brotli's large-window distances past 2^31 threw an uncaught exception or decoded
  wrongly. A distance code whose value does not fit is now corrupt data. (#236)
- Fixed: the shared LZ output checked the output and ratio limits only on its own buffer
  boundaries, so the final flush of a stream could write past `maxUncompressedBytes`. It now
  checks before every write to the sink. (#237)
- Fixed: a streamed LZ window just under a power of two made the output slide a few bytes at a
  time, which cost minutes of copying on a 44 KB ZIP. A slide now frees at least 1 MiB or
  grows the buffer. (#240)
- Fixed: the xz streaming decoder applied only one of several Delta filters in a block, and
  the parallel xz split did not check the index CRC, padding or footer CRC and could overflow
  on a hostile index. (#194, #195, #196)
- Fixed: an LZMA or LZMA2 stream whose dictionary does not fit one array now fails with
  `ArchiveUnsupportedException` instead of a negative array size, and 7z's LZMA2 dictionary
  byte is read unsigned. (#197, #198)
- Fixed: a match that reaches before the output still held is corrupt data, not an index
  error. (#257)
- Fixed: `ArchiveKodec.open` on the last part of a split ZIP archive (`name.zip`) opened an
  empty TAR when that part started inside a run of zeros, as it can when a stored member spans
  the split. When the options give volumes, which TAR does not read, a source that starts with
  TAR's end record of zeros and ends in a ZIP end record opens as ZIP. Without volumes the TAR
  header keeps its priority over ZIP's footer search, as before.
- Fixed: `SquashfsWriter` walks the tree with its own stack, so a deep tree no longer overflows
  the 1 MiB thread stack on Windows.
- Fixed: `archivekodec-io` compiles for macOS again. Kotlin/Native's macOS bindings have no
  `openat`, so `extractTo` calls it through `syscall` there.
- Fixed: `WimWriter` and `WimReader` also walk directories with their own stack, so a tree 1024
  directories deep no longer overflows the 1 MiB thread stack on Windows.
- Fixed: `archivekodec-io` compiles for Android native again. `mkdirat` takes a 16-bit mode on the
  32-bit targets and a 32-bit one on the 64-bit targets, so each pair has its own call.
- Build: CI's gates hold on shared runners. Each benchmark operation's baseline is the slowest of
  three CI runs (one operation varied 4.5 times between them with no code change), and an operation
  is judged by its geometric mean over its inputs, with a single input failing only beyond 10 times. The size probes
  compile against a pinned `android.jar` (`android-37.2`) and run on Java 21, and their JVM row is
  recorded again. The ratio gate measures the packaged reference tools, not the runner's newer
  copies. The Android emulator job stops with the emulator's log instead of waiting for its timeout.
  The Apple lane is two jobs side by side, `apple` (the macOS, iOS, tvOS and watchOS tests) and
  `apple-swift` (every platform built, the klib ABI check, frameworks and the Swift package):
  together they took over four hours.
  The Android device run keeps its 512 MiB heap (API 36's dalvikvm crashed on start with 1 GiB)
  and leaves out `EncoderLevelsTest.largeLzmaLevels`, LZMA's levels 7 to 9, which need more.
- Fixed: the `ArchiveKodecKit` and `ArchiveKodecIo` Apple frameworks re-export every ArchiveKodec
  module they depend on. Since the formats and codecs moved into their own modules, Swift could
  not see `ZipWriter`, `Lz4` or the other types outside the umbrella. The Swift consumer check
  runs first in the `apple-swift` job, and its list of names banned from the headers keeps
  `asAutoCloseable` only: LZ4's block functions are public API, and the SPI's types are visible to
  Swift as they are on the JVM.
- Fixed: `FormatSpec.open` declares `@Throws(ArchiveException::class)`, so Swift receives its
  `ArchiveUnsupportedException` as an `NSError` rather than crashing. The Swift consumer's header
  check, which requires an `NSError` bridge on every method with a listed selector, now leaves out
  the `@ArchiveKodecSpi` types and the classes nested in them: with every module exported, an SPI
  checksum's `update(data:)`, which does not throw, shares a selector with the API's. It lists
  every missing bridge with its class, then still builds and runs the Swift consumers, so one CI
  run reports the headers and Swift together. `CoreSmoke.swift` passes `BuiltInCryptoProvider`,
  which replaced `CryptoProvider.DEFAULT` in 0.2.0; the Swift consumer had not compiled since.
- Build: the Android API 21 device run no longer aborts in `HuffmanCodeTest`. `Random.nextDouble()`
  loads kotlin.random's platform default, which reads `android.os.Build`, a class a bare `dalvikvm`
  cannot load; ART 5.0 then aborts the runtime. The test computes the same double from
  `nextBits`, so its cases are unchanged.
- Fixed: `HfsWriter` orders HFS+ names the same on every platform and runtime. It case folded
  names with `lowercaseChar()`, whose answers follow the runtime's Unicode version, so on JDK 25
  (Unicode 16) names with U+1C89, U+A7CB, U+A7CC, U+A7DA or U+A7DC were folded where HFS+ does
  not fold them, and `fsck.hfsplus` found the catalog's keys out of order. The fold is now a
  fixed table of 654 characters in 102 runs: Unicode 15.0's simple lowercase mappings without
  the characters HFS+ leaves unfolded, recorded in reference/REFERENCES.md and NOTICE.
- Build: CI's JVM, Node, Wasm, Linux, Android and Java consumer job may run for 180 minutes, as
  the Apple jobs may. It takes 85 to 100 minutes and ran out of its 120 on one runner.
- Docs: the API reference builds again. The `archivekodec` module's Dokka settings still named a
  `src@js` folder, which the module split moved to `archivekodec-js`, so `./kotlin do dokka`
  failed; CI's docs job now runs `dokka` and `dokkaSite` as separate commands, so such a failure
  stops the job with its own error.
- Docs: the documentation site builds again in strict mode, and `docs/speed.md` is in the
  site's navigation under Reference.
- Build: the `Release candidate` workflow releases a pre-release version (`1.0.0-beta01`,
  `1.0.0-rc1`) as a pre-release: on Maven Central, but on npm's `next` tag and as a GitHub
  pre-release, not as the latest release.
- Changed (breaking, source and binary): the opt-in markers are renamed for 1.0.
  `InternalArchiveKodecApi` is now `ArchiveKodecSpi`, in the new
  package `io.github.yuroyami.archivekodec.spi`, and is the service-provider interface: stable
  within a major version for modules of the same release. `ExperimentalArchiveImplementation`
  is now `ArchiveKodecImplementationApi`, with the same rule: calling is stable, implementing
  may need source changes in a minor release. Replace the names in `@OptIn` and in compiler
  `optIns`. `docs/api-stability.md` states what 1.0 freezes.
- Added: `SpiVersion`. Each built-in registrar (`FlateCodecs.register` and the others) checks
  that its module was built for the same SPI version as `archivekodec-base`, and fails naming
  both, instead of failing later with a missing method.
- Added: `ArchiveException.kind`, an `ArchiveErrorKind` (format, unsupported, limit, size,
  password, authentication, path, I/O, closed, other) that tells failures apart the same way
  in every facade. JavaScript errors thrown by the npm module carry it as a lower-case `kind`.
  `docs/facades.md`, generated from `facades.toml`, lists every operation's name in Kotlin,
  Java, JavaScript and Swift.
- Added: npm subpaths. `archivekodec/gzip`, `/zlib`, `/deflate`, `/zstd`, `/brotli`, `/bzip2`,
  `/xz`, `/lzma`, `/lz4`, `/snappy`, `/zip`, `/tar` and `/7z` each import only their module, so
  a bundle with `archivekodec/zlib` alone is about a seventh of one with the root. The package
  is now `"type": "module"` with an `exports` map; the root import is unchanged.
- Build: a `Release candidate` workflow stages a version on Maven Central (validated, not
  released), npm (`next`) and a GitHub pre-release, installs it into clean Gradle, Maven, npm
  and SwiftPM consumers, and releases the checked bytes only after the owner approves.
- Docs: new pages on choosing modules, threads and ownership, and moving from java.util.zip,
  Commons Compress, pako, fflate, JSZip or ZIPFoundation.
- Added: `extractTo(directory, options)` in `archivekodec-io` writes entries into a folder,
  creating files exclusively and never following a link below it (`openat` and `O_NOFOLLOW` on
  Apple, Linux and Android native, `java.nio.file` on the JVM and Android 8+, `CREATE_NEW` on
  Windows, Node's `fs` on Kotlin/JS). `ExtractOptions` sets what a taken name does (fail, skip,
  rename), Windows-portable names, and symbolic links, which are off by default and created
  last with their resolved target.
- Added: `PortableNames` in `archivekodec-base`: whether a path can be created on Windows, and
  an escaped form that can.
- Added: `ArchiveLimits.checkDecoderMemory(bytes, what)`. LZ4 frames and legacy blocks, LZOP
  blocks, CAB folders in LZX and WIM chunks of every method now declare their memory against
  `maxDecoderMemory` before allocating, and a 7z folder's intermediate coder outputs count
  against `maxUncompressedBytes`.
- Changed: TAR global pax headers may set at most 1,024 keywords together
  (`ArchiveUnsupportedException` beyond), so every member costs the same to read.
- Fixed: SquashFS directories nested 1,025 deep overflowed the JVM stack before the depth
  check; the walk keeps its own stack.
- Added: `archivekodec-accel-node`, the Node.js zlib and brotli codecs for Kotlin/JS
  (`NodeCodecs.register`), byte-identical in what they decode.
- Added: `archivekodec-accel-apple`, DEFLATE, zlib and gzip through the system libz on iOS,
  macOS, tvOS and watchOS (`AppleCodecs.register`). Whole-array decoding falls back to the pure
  codec whenever libz did not read the whole input cleanly within the limits, so outputs, errors
  and limit errors are the pure codecs'; plain-level encoding writes libz's bytes. Nothing native
  is bundled. The Compression framework codecs (LZFSE, LZ4, LZMA) are not in it yet.
- Added: staged ZIP and 7z writing (`StagedArchiveWrite`, `ZipWriter.staged`,
  `SevenZipWriter.staged`) and `ParallelArchives.write`, whose output matches the one-thread
  writers byte for byte.
- Added: self-extracting LHA archives are read: when the input does not start with a header,
  `LhaReader` reads from the first header that parses in the first MiB. The sniffer still looks
  only at the start, so open them as `lha`. Before, they were refused.
- Added: interleaved ISO 9660 files (a file unit size and interleave gap in their directory
  record) are read from their file units. Before, they were listed and refused on read.
- Added: 7z folders of 7-Zip-zstd's (and NanaZip's) zstd coder, `04F71101`, read and written
  through `ZstdCodecs`' registration (`SevenZipCoder.zstd`, level 3 by default; libarchive and
  bsdtar read them, stock 7-Zip does not). Five archives of libarchive's test suite that were
  refused now match bsdtar.
- Added: LHA's UTF-16 file and directory names (UNLHA32's extended headers 0x44 and 0x45) are
  read, and take the place of the code-page names.
- Added: WIM symbolic links and junctions are listed as symbolic links, with
  `ArchiveEntry.linkTarget` from their reparse data as `wimlib-imagex apply` gives it: '\'
  becomes '/', and an absolute target loses its `\??\` prefix and drive letter. A link to a
  directory is no longer listed as a directory. Listing reads each link's reparse data under the
  reader's limits, so a link inside a solid resource needs that chunk's decoder memory. Before, a
  link listed its (empty) data and its target was not exposed.
- Added: RAR5 members' BLAKE2sp hashes are checked, as their CRC-32 is, tweaked by the key when
  the member is encrypted. A mismatch is an `ArchiveFormatException`. Before, they were read
  without a check.
- Added: XAR reads SHA-224, SHA-384 and SHA-512 checksums, and `XarWriter` writes SHA-512
  (`checksum = "sha512"`, header algorithm 4, which 7-Zip checks). RPM checks SHA-224, SHA-384
  and SHA-512 file digests (`_binary_filedigest_algorithm` 9 to 11). Before, these went
  unchecked.
- Changed: every format and codec the
  library reads is now written too, except RAR. The CI differential job runs every writer's
  interop test against the reference tools. The size-probe baseline was recorded again: the
  ZIP read probes grew by 3 KB in JS gzip for split-ZIP reading, and zlib is unchanged.
- Added: `DmgWriter` writes Apple disk images as
  `hdiutil create` lays them out: `writeVolume` puts an `HfsWriter` volume in a GUID partition
  table (protective MBR, both GPTs, the volume from sector 40) or alone, and `writeImage` wraps
  raw bytes as one partition. Chunks of 1 MiB (512 B to 16 MiB) are compressed with zlib (the
  default), bzip2 or LZFSE, or stored, raw when compression does not shrink them and zero fill
  when they are zeros; each partition's `mish` block carries its CRC-32 and the `koly` trailer
  the data fork's and the master CRC-32. It streams, holding one chunk, and derives GUIDs and
  the segment ID from the content. `dmg2img` and 7-Zip read the images, and `fsck.hfsplus`
  accepts the volume `dmg2img` unpacks.
- Added: `HfsWriter` writes HFS+ and HFSX volume images
  from `EntrySpec` lists, to a `ByteArray` or a `ByteSink`, in one pass that reads each entry's
  data once: the volume header and its alternate, the allocation file, the catalog B-tree (of
  any depth) with thread records, the extents overflow and attributes B-trees. Names are
  decomposed as macOS stores them (Unicode 3.2) and ordered with HFS+'s case folding, which was
  checked against `fsck.hfsplus` for every BMP character, or by code unit on HFSX. Folders,
  files, resource forks from `file:rsrc` entries, hard links (through `iNode` files in the
  private folder, with macOS's link chains), symbolic links, devices, FIFOs and sockets keep
  their modes, owners, four dates and inline extended attributes. `fsck.hfsplus -n -f` accepts
  every block size from 512 bytes to 64 KiB, and 7-Zip extracts the files.
- Added: `RpmWriter` writes binary RPM packages from a
  `RpmWriter.Package` (name, epoch, version, release, architecture, OS, summary, description,
  license, group, URL, build time and host when given, requires, provides and conflicts) and
  `EntrySpec` lists, laid out as rpmbuild 4.18 writes them: the lead, the signature header (the
  main header's SHA-256 and SHA-1, the MD5 of header and payload, sizes), the main header with
  region tags, the file list sorted by path (SHA-256 digests, modes, owner names, times, link
  targets, device numbers, inodes shared by hard links) and the `rpmlib()` requirements, and a
  newc payload compressed with gzip (the default), bzip2, xz or zstd, or stored, with its
  SHA-256. No clock is read and nothing is signed. `rpm -K --nosignature`, `rpm -qp`,
  `rpm -qlvp` and `rpm2cpio | cpio -idm` (rpm 4.18.2) check, list and extract every compression.
- Added: `LhaWriter` writes LHA archives from
  `EntrySpec` lists, to a `ByteArray` or a `ByteSink`, as LHa for UNIX writes them: `-lh5-`
  (the default), `-lh6-` and `-lh7-` members from a new LZ77 and static Huffman encoder written
  from the format (Lhasa has no encoder), `-lh0-` when a method does not shrink a member, per
  archive or per entry; header levels 2 (the default), 1 and 0 with the Unix extensions;
  directories and symbolic links (`name|target`), modes, uid and gid, owner and group names,
  modification times and CRC-16 checks. No clock is read. Lhasa 0.4.0's `lha t` and `lha x` and
  bsdtar 3.7.2 test and extract the archives at every method and level.
- Added: `XarWriter` writes XAR archives from
  `EntrySpec` lists, to a `ByteArray` or a `ByteSink`: member data stored, zlib
  (`application/x-gzip`, the default, as `xar -c`), bzip2, xz or LZFSE, per archive or per
  entry; SHA-1, SHA-256 or MD5 table and data checksums; directories (missing parents added),
  symbolic and hard links (`<type link="original">` as xar and libarchive write them), devices,
  FIFOs and sockets, modes, owners and their names, the three times (to the second) and
  extended attributes. No clock is read. bsdtar 3.7.2 lists and extracts the archives (all but
  LZFSE and SHA-256, which it does not read), and 7-Zip 23.01 tests and extracts those it reads
  (stored, gzip and bzip2 data, no links or devices).
- Added: LZFSE and LZVN encoders, ported from Apple's
  lzfse 1.0 (BSD-3-Clause): `Lzfse.compress` writes the bytes `lzfse -encode` writes (a raw
  block under 8 bytes, one LZVN block under 4 KiB when smaller, LZFSE v2 blocks above), checked
  byte for byte against the tool on the Canterbury corpus, noise, runs and a multi-block mix,
  and `Lzfse.compressLzvn` writes raw LZVN streams. `LzfseCodecs.LZFSE`, `LZVN` and `ALL` are
  now `Codec`s (they were `Decoder`s, unreleased), and `LzfseCodecs.register` adds both halves.
- Added: `WimWriter` writes WIM images from
  `EntrySpec` lists, one image (`writeEntries`) or several (`writeImages`, with names,
  descriptions and creation times in the XML data), to a `ByteArray` or a `RandomAccessSink`:
  uncompressed, or XPRESS Huffman or LZX chunks of 2^12 to 2^21 bytes at wimlib's levels 1 to 100
  (LZX level 50 in 32 KiB chunks by default, as `wimlib-imagex capture`); file data stored once
  per SHA-1 within and across images; alternate data streams from entries named `file:stream`;
  hard links as one inode; NTFS times and Windows attributes. Data is streamed a chunk at a time.
  The same entries and options give the same bytes (the GUID is derived unless given).
  `wimlib-imagex` 1.14.4 verifies and applies every compression and chunk size, and 7-Zip 23.01
  extracts them; sizes are within 3% of wimlib's own capture.
- Fixed: `WimReader` named XPRESS entries' codec `CodecId("xpress")` rather than
  `CodecId.XPRESS_HUFFMAN`; LZX entries were already `CodecId.LZX`.
- Added: `IsoWriter` writes ISO 9660 images from
  `EntrySpec` lists: levels 1 to 3, Rock Ridge 1.10 (PX, PN, SL, NM, TF, ZF; SUSP SP, CE and ER),
  Joliet, files of 4 GiB or more in several extents, an El Torito no-emulation boot entry with
  an optional boot information table, and zisofs version 1 (`Options.zisofs`, or a ZLIB
  method per entry). The same entries and options give the same bytes. xorriso 1.5.6, bsdtar
  3.7.2 and 7-Zip extract what `IsoReader` reads, and isovfy finds no errors.
- Added: a HUFF/CDIC encoder (MOBI compression 17480).
  `HuffCdic.encode(records, HuffCdicOptions)` builds one phrase dictionary for all the text
  records of a book (the repeated substrings of a suffix array over a sample of the book, kept
  by what they save in an optimal parse, and the 256 single bytes), a canonical code of up to
  32 bits, and returns the HUFF record, as many CDIC records as the phrases need and the
  encoded records (`HuffCdic.Encoded`). Phrases are stored as HUFF/CDIC data of shorter phrases
  where that is smaller. The output is deterministic. On the English Canterbury texts as one
  book it takes 35.6% of the text against PalmDOC's 57.0%; our decoder and Calibre's read it
  back (`HuffCdicCalibreInteropTest`, when `calibre-debug` is installed).
- Added: ZIP editing in place and folder archiving.
  `ZipEditor.append` adds entries after the last member with a new central directory, and
  `ZipEditor.delete` removes entries by rewriting the directory, leaving their data or, with
  `compact`, moving the later members down; kept members are copied byte for byte (data
  descriptors, ZIP64 fields, ZipCrypto and AES alike), comments and prefixes stay, ZIP64 end
  records are written when needed, split and spanned archives are refused, and a failed edit
  without compaction restores the archive. Checked with `unzip -t`, `zipinfo` and `7z t` on
  archives from `java.util.zip`, Info-ZIP and 7-Zip. `RandomAccessSink.truncate` (implemented by
  `ByteArrayRandomAccessSink` and `FileRandomAccessSink`) and `FileRandomAccessSink` on every
  target with a file system, not only the JVM and Android. `archivekodec-io` adds `archive`, the
  mirror of `extract`: it writes a folder as ZIP, TAR (optionally gzip, xz or zstd compressed),
  cpio, 7z, ISO 9660 or SquashFS, in sorted order with streamed file data and progress, symbolic links recorded as
  relative links and links out of the folder refused unless followed (`FolderLinks`), and
  `folderEntries` for other writers.
- Added: the groundwork of complete writing. `MethodEncoder`
  and `CodecRegistry.withMethodEncoder` bind encoders to archive methods, as `MethodDecoder` does
  for decoders. `ZipWriter` and `ZipStreamWriter` write Deflate64 (9) with any registry, and
  bzip2 (12), LZMA (14, with the end marker), zstd (93), xz (95) and PPMd (98) through the
  registry they are given (`Codecs.REGISTRY`, or `ZipWriter.METHODS` with the modules
  registered), with per-entry `options`; 7-Zip reads each, and `ZipReader` also reads zstd as
  the deprecated method 20. `EntrySpec` describes an entry for any writer (type, data as bytes
  or a source, link target, mode, ids, owner names, four `ArchiveTime`s, devices, extended
  attributes, Windows attributes, sparse holes, method and options), and `ZipWriter`, `TarWriter`,
  `ArWriter` and `CpioWriter` take lists of it (`writeEntries`, with `ArchiveWriteOptions`), and
  `ZipStreamWriter` and `TarStreamWriter` one at a time (`put`), dropping what their format cannot hold or, when `strict`, refusing it.
  TAR writes all of pax from it: long names and links, sizes past 8 GiB, nanosecond times,
  large ids, owner names, `SCHILY.xattr`, symbolic and hard links, devices, FIFOs and GNU sparse
  1.0, which GNU tar 1.35 and bsdtar 3.7.2 extract. `ArWriter` writes GNU and BSD symbol indexes
  from `FileSpec.symbols` and GNU thin archives (`writeThin`), which `ar t` and
  `nm --print-armap` read. The 7z module has a BCJ2 encoder, after the LZMA SDK's `Bcj2Enc.c`,
  byte-identical to the SDK's C encoder, which `SevenZipWriter` uses. The same input gives the same
  bytes: no writer reads a clock.
- Added: a 7z writer. `SevenZipWriter.writeEntries` writes
  `EntrySpec`s to a `ByteArray` or a `RandomAccessSink`, and `SevenZipStreamWriter` one at a time,
  as `SevenZipWriteOptions` sets: Copy, LZMA and LZMA2, and PPMd, bzip2, Deflate and Deflate64
  through the codec registry (`MethodEncoder`s bound with `withMethodEncoder`, D1); up to three
  delta and branch filters, or BCJ2 laid out as `7z -mf=BCJ2` writes it; solid folders limited by
  size and file count, or one per file; LZMA-compressed headers; AES-256 for the data and the
  header (`-mhe`), with the salt and IVs from the `CryptoProvider`, which gains
  `aesCbcEncrypt`; empty files and directories, symbolic links, times to 100 ns, Windows
  attributes and Unix modes. 7-Zip 23.01 tests and extracts every combination to the same files
  (RISC-V needs 7-Zip 24), and libarchive 3.7.2 all but AES, Deflate64 and stacked filters. The
  same entries and options give the same bytes, encryption aside.
- Added: a SquashFS writer. `SquashfsWriter.writeEntries`
  writes SquashFS 4.0 images from `EntrySpec`s, to a `RandomAccessSink` a block at a time or as
  a `ByteArray`, with gzip, LZMA, LZO, xz (with branch filters), LZ4 (and HC) or zstd and their
  compressor options as `mksquashfs` writes them, blocks of 4 KiB to 1 MiB, fragments, holes,
  duplicate files stored once, hard and symbolic links, devices, FIFOs, sockets, owners, `user.`,
  `trusted.` and `security.` extended attributes, directory indexes and the export table. The
  encoders are bound as `MethodEncoder`s for `squashfs` 1 to 6 in the flate, lzma, fast and zstd
  modules (`SquashfsWriter.METHODS`). The same entries give the same bytes, and
  `unsquashfs -lln` lists an image as it lists `mksquashfs -reproducible`'s of the same tree;
  `unsquashfs` 4.6.1 and the Linux kernel read every compressor, 7-Zip all but LZ4 and zstd.
  `SquashfsReader` now lists extended attributes as `ArchiveEntry.xattrs`.
- Added: LZX, XPRESS Huffman, LZNT1 and raw LZO1X as public codecs (`CodecId.LZX`,
  `XPRESS_HUFFMAN`, `LZNT1`, `LZO1X`; `Codecs` and `CabWimCodecs`), each with an encoder:
  LZX and XPRESS at wimlib's levels 1 to 100, which wimlib 1.14.4 decompresses; LZNT1 after
  MS-XCA, whose examples it decodes; LZO1X and lzop at lzop's levels 1 to 9 (LZO1X-1(15),
  LZO1X-1, LZO1X-999), which `lzop -t` checks. `CabWriter` writes CAB from `EntrySpec` lists:
  stored, MSZIP (32 KiB `CK` blocks, each primed with the last) and LZX folders, files across
  folders, and cabinet sets split at a size into one sink per cabinet (`writeSet`) with files
  and data blocks continued across them. cabextract 1.11, `gcab -x` (single cabinets) and
  bsdtar read it back; the same input gives the same bytes.
- Added: two modules, registered in the core's `Formats.REGISTRY` and the sniffer.
  `archivekodec-rpm` reads RPM packages (`RpmReader`, `ArchiveFormat.RPM`): the file list from
  the header, cpio payloads (newc and rpm 4.12's stripped cpio) compressed with gzip, bzip2, xz,
  LZMA or zstd, or stored, header SHA-256/SHA-1 and MD5, SHA-1 and SHA-256 file digest checks,
  checked against `rpm2cpio | cpio -idm`. `archivekodec-dmg` reads Apple disk images
  (`DmgReader`, `ArchiveFormat.DMG`): UDIF zero, raw, ADC, zlib, bzip2, LZFSE and LZMA chunks,
  with the files of an HFS+ partition, else the partitions as raw images, checked against
  `dmg2img` and `7z x`; and HFS+ and HFSX volume images (`HfsReader`, `ArchiveFormat.HFS`):
  resource forks as `file:rsrc` entries, hard and symbolic links, extended attributes and
  `decmpfs` files compressed with zlib, LZVN or LZFSE. APFS is not read.
- Added: the RAR reader reads RAR 1.5 and 2.0 compression (with RAR 2.0's multimedia
  compression), RAR 3.x AES-128 and RAR5 AES-256 encryption of members and headers (with the
  password from `ArchiveOpenOptions.password`; RAR5's password check tells a wrong password
  from damaged data), and volume sets through `ArchiveOpenOptions.volumes`, with members split
  across volumes streamed across them. The new `RarReader(source, options)` takes the options;
  `SiblingVolumes` finds `name.part1.rar`, `name.part2.rar`, ... and `name.rar`, `name.r00`,
  `name.r01`, .... RAR 1.5 and 2.0 and RAR 3.x encryption are ported from XADMaster with its
  copyright holders' permission; RAR5 encryption follows RARLAB's technote. Checked against unar
  and 7-Zip on archives from libarchive, SharpCompress and rarfile. archivekodec-rar now depends
  on archivekodec-crypto-builtin.
- Added: three modules, registered in the core's `Formats.REGISTRY` and the sniffer.
  `archivekodec-lzfse` decodes Apple's LZFSE and LZVN (`Lzfse`, `LzfseCodecs`), whole or
  streamed, ported from Apple's lzfse (BSD-3-Clause) and checked against `lzfse -encode`; it
  has no encoder, so `Codecs.REGISTRY` does not list it. `archivekodec-xar` reads XAR and macOS
  `.pkg` archives (`XarReader`, `ArchiveFormat.XAR`): stored, gzip, bzip2, xz, LZMA and LZFSE
  members, SHA-1, SHA-256 and MD5 checksums, links and extended attributes, checked against
  bsdtar. `archivekodec-lha` reads LHA/LZH and LArc archives (`LhaReader`, `ArchiveFormat.LHA`):
  `-lh0-`, `-lh1-`, `-lh2-`, `-lh4-` to `-lh7-`, `-lhx-`, `-lk7-`, `-lzs-`, `-lz4-`, `-lz5-`,
  `-pm0-`, `-pm1-` and `-pm2-`, header levels 0 to 3, CRC-16 checks, with decoders ported from
  lhasa (ISC) and checked against lhasa's `lha x` on its test archives (`-lh2-` is ported from
  compcol, MIT, and lhasa cannot read it); `-lh3-` is refused.
- Added: cabinet sets and split WIMs through `ArchiveOpenOptions.volumes`. `CabReader` follows
  the previous and next cabinet names from any cabinet of a set, merges folders continued across
  cabinets and joins data blocks split between them, checked against cabextract 1.11; `WimReader`
  reads a split WIM (`name.swm`, `name2.swm`, ...) from its first part, checking each part's GUID
  and number, checked against `wimlib-imagex apply` 1.14.4. `SiblingVolumes` knows the `.swm`
  naming, and both readers take a new `(source, ArchiveOpenOptions)` constructor.
- Added: the ISO reader decompresses zisofs files (versions 1 and 2, zlib, as xorriso writes
  them) and reads UDF 1.02 to 2.60 images: file entries and extended file entries, all
  allocation descriptor kinds, embedded data, sparable, VAT and metadata partitions, symbolic
  links. Bridge images list Rock Ridge, else UDF, else Joliet; the new
  `IsoReader(source, nameDecoder, limits, udf = false)` lists the ISO 9660 tree. A zisofs block's
  memory counts against `ArchiveLimits.maxDecoderMemory`. archivekodec-iso now depends on
  archivekodec-flate.
- Added: multi-volume reading. `ArchiveOpenOptions.volumes` takes a `VolumeResolver` that
  supplies the other volumes, and `ConcatenatedSource` joins them into one source;
  `archivekodec-io`'s `SiblingVolumes` finds them next to the first file. The 7z reader reads
  `.7z.001` sets, and the ZIP reader reads split archives (`zip -s`, opened on `name.zip`) and
  byte splits (`name.zip.001`), checked against 7-Zip and Info-ZIP. Without a resolver these
  archives are refused as before, with a message naming the option; `ArchiveLimits.maxSegments`
  also caps the volume count.
- Added: the CAB reader reads Quantum folders (windows of 2^10 to 2^21 bytes), written from
  Matthew Russotto's format description with libmspack's `qtmd.c` read as a description only. It
  streams through its window, counts that window against `ArchiveLimits.maxDecoderMemory`, and
  decodes byte for byte as cabextract does.
- Added: LZ4 dictionaries (`Lz4Dictionary`, `Lz4Options.dictionary`, `FastCodecs.lz4Decoder`),
  with frame dictionary IDs, interoperating with `lz4 -D`; PPMd's freeze restore
  (`PpmdRestore.FREEZE`), after 7-Zip's `Ppmd8.c` with `PPMD8_FREEZE_SUPPORT`; and brotli's large
  window up to 2^30 (`BrotliOptions.largeWindow`, `BrotliCodecs.LARGE_WINDOW_DECODER`), byte for
  byte as `brotli --large_window`. Output without these options is unchanged.
- Added: the WIM reader reads LZMS resources and solid resources (`.esd` files and
  `wimlib-imagex --solid`, LZMS, LZX or XPRESS), with LZMS written from wimlib's format
  description and its Huffman construction ported from wimlib's MIT `compress_common.c`; a
  chunk's memory counts against `ArchiveLimits.maxDecoderMemory`. Alternate data streams are
  listed as entries of their own, `file:stream`, and the new `ArchiveEntry.streamOf` names the
  member a stream belongs to. Fixed: a reparse point's reparse data (a symbolic link's target)
  was read as its content; it now reads its unnamed data, as `wimlib-imagex apply` does.
- Added: zstd dictionaries, ported from zstd 1.5.5: `ZstdDictionary.of` reads `zstd --train`
  dictionaries and raw content, `ZstdOptions.dictionary` encodes with one at every level
  (`zstd -D`), `ZstdCodecs.decoder(dictionaries)` decodes frames that name one, whole or
  streamed, and `ZstdDictionary.train(samples, capacity)` trains one as `zstd --train` does. A
  frame that needs a dictionary that was not given throws `ArchiveUnsupportedException`; one
  naming a dictionary none of those given has throws `ArchiveFormatException`.
- Changed: encoders without options now use their reference tool's default, so their output
  changes: `compress` on LZMA, LZMA2 and xz uses preset 6 (`xz -6`, was 3), lzip `lzip -6`,
  brotli quality 11 (was 1) and PPMd 7-Zip's level 5 (was order 6 with memory by input size).
  Streaming sessions without options keep bounded memory: LZMA codecs preset 3 and brotli
  quality 1. `archivekodec-brotli` alone encodes quality 1 without options, its highest.
- Added: `ZstdOptions.longDistance`, zstd's long-distance matching (`zstd --long`) with a
  128 MiB window, ported from zstd 1.5.5.
- Added: the RISC-V branch filter (`BranchArchitecture.RISC_V`, xz 5.6's `--riscv`), read in xz,
  7z and SquashFS and written in xz, after xz's `riscv.c`; streams from xz 5.6.3 are checked in.
- Added: 7z BCJ2 folders, the four-stream x86 filter 7-Zip uses for executables (`-mf=BCJ2`),
  after the LZMA SDK's decoder; checked against archives 7-Zip writes.
- Added: ZIP's legacy methods Shrink (1), Reduce (2 to 5, factors 1 to 4) and Implode (6, 4 or
  8 KiB window, two or three trees), from PKWARE's APPNOTE, read by `ZipReader` and
  `ZipStreamReader` with any registry; entries list them as `shrink`, `reduce` and `implode`.
  Checked against archives from PKZIP, Info-ZIP UnZip's and 7-Zip's output, and PKZIP 0.92's
  Reduce streams.
- Changed: the codecs moved out of the core into modules of their own, which the core depends on
  and exports, so a dependency on `archivekodec` sees the same API: `archivekodec-document` (LZW,
  PackBits, PalmDoc, HUFF/CDIC), `archivekodec-brotli`, `archivekodec-zstd`,
  `archivekodec-bzip2`, `archivekodec-ppmd`, `archivekodec-lzma` (LZMA, LZMA2, xz, lzip, BCJ) and
  `archivekodec-fast` (LZ4, Snappy, LZO). Each is a named JVM module
  (`io.github.yuroyami.archivekodec.zstd` and so on).
- Changed: the archive formats and the built-in crypto moved out of the core the same way:
  `archivekodec-crypto-builtin` (`BuiltInCryptoProvider`), `archivekodec-zip`,
  `archivekodec-sevenzip`, `archivekodec-rar`, `archivekodec-iso`, `archivekodec-cab-wim` (CAB and
  WIM) and `archivekodec-squashfs`. The core keeps the facade (`ArchiveKodec`, `Codecs`, `Formats`,
  the sniffer and the layered readers) and exports every module. A consumer that reads only ZIP
  can depend on `archivekodec-zip` and open archives with `FormatRegistry.of(ZipReader.FORMAT)`.
- Added: an object per codec module listing its codecs, for a consumer that depends on that
  module alone: `ZstdCodecs.ZSTD`, `LzmaCodecs.XZ`, `FastCodecs.LZ4`, `DocumentCodecs.LZW`,
  `FlateCodecs.GZIP` and the rest, each with `ALL` for `CodecRegistry.EMPTY.with(codec)`. They
  are the same objects as the `Codecs` members of the same name.
- Changed: the size probes gain basic-zip, a consumer of `archivekodec-zip` alone, checked to load
  classes only from that module and the modules it uses. The module-path check covers every
  published jar.
- Added: `io.github.yuroyami:archivekodec-bom`, which pins every module and each of its platform
  artifacts to one version. `docs/index.md` shows it in a Gradle version catalog and in Maven,
  with the enforcer rule that rejects a module left at an older version. A CI job publishes every
  module locally and checks that the modules ask for each other at one version, that Gradle
  resolves a mix upward, and that Maven with the BOM resolves one version.
- Added: `LevelOptions(level)`, which every encoder with levels takes by its reference tool's
  numbering, and `Encoder.levels`, the range it takes (null for an encoder without levels, which
  rejects `LevelOptions`). DEFLATE, zlib and gzip take 0 to 9, bzip2 1 to 9, LZ4 1 to 12, the
  LZMA family 0 to 9 and zstd -7 to 22.
- Added: `LzmaOptions` (`level` 0 to 9 and `extreme`, xz's presets) for the LZMA, LZMA2, xz and
  lzip encoders, and `LevelOptions` for them. Levels 4 to 9 use a binary-tree match finder and an
  optimal parser over the model's prices, levels 0 to 3 a hash chain and xz's fast parser; on the
  Canterbury Corpus each is within 1% of `xz -N` (and the lzip encoder, with lzip's presets, of
  `lzip -N`). Without options the encoders use level 3, so their speed holds; their output is
  smaller than before (xz 1.151 of `xz -6` before, 1.122 now; `LzmaOptions()` gives 1.006).
- Changed: LZMA2 keeps the state across chunks, as liblzma does, and resets it only after a
  chunk stored uncompressed.
- Added: xz filters and blocks on write: `LzmaOptions.filters` (`XzFilter.Delta`,
  `XzFilter.Branch` for x86, PowerPC, IA-64, ARM, ARM-Thumb, SPARC and ARM64) and
  `LzmaOptions.blockSize`, as `xz --x86` and `xz --block-size`. The branch filters gain public
  encoders in `Bcj`.
- Changed: CRC-32C uses `java.util.zip.CRC32C` where the runtime has it (Java 9 and later,
  Android 8 and later), and the table CRCs on the other platforms read 16 bytes a step.
- Added: DEFLATE levels 10 to 12 (libdeflate's near-optimal parser, the same bytes as
  `libdeflate-gzip -10` to `-12`) and a Zopfli mode, `DeflateOptions.iterations` (the same bytes
  as `zopfli --iN`), for DEFLATE, zlib, gzip and ZIP entries. `LevelOptions` takes 0 to 12 for
  these codecs.
- Added: `PpmdOptions` (`level` 1 to 9 as 7-Zip's, `order`, `memoryMiB`, `restore`) and
  `LevelOptions` for the PPMd encoder; every level writes the same number of bytes as
  `7z a -tzip -mm=PPMd -mx=N` on the Canterbury Corpus. Also a PPMd var.H encoder for 7z
  (`Ppmd7z.compress`, internal API for the 7z writer to come), matching `7z a -m0=PPMd -mx=N`.
- Added: `ZstdOptions` (`level` -7 to 22, zstd's levels) and `LevelOptions` for the zstd encoder,
  which is rewritten after zstd's design: Huffman-coded literals, FSE tables built per block or
  reused from the last, repeat offsets, and zstd's strategies with its parameter tables by input
  size (fast and dfast hash tables, a hash chain with lazy matching, a binary tree, and the
  optimal parser of btopt, btultra and btultra2). On the Canterbury Corpus every level is within
  1% of `zstd -N` (zstd 1.5.5); the default, level 3, went from 1.575 of `zstd -3` to 1.000.
  Above 2 MiB of input the default frame declares a 2 MiB window, as `zstd -3` does; no level
  declares more than 8 MiB.
- Added: `BrotliOptions` (`quality` 0 to 11 and `window`, 10 to 24) and `LevelOptions` for the
  brotli encoder, which is now a port of the brotli 1.1.0 encoder: the fragment compressors of
  qualities 0 and 1, the hashers, static dictionary, block splitting and context modeling of 2
  to 9, and the binary tree, shortest-path parser and histogram clustering of 10 and 11. On the
  Canterbury Corpus `compress` gives the same bytes as `brotli -q N` at every quality, and a
  session the same bytes as `brotli -q N -w 22` on a pipe. Without options the encoder uses
  quality 1, which replaces the earlier single-chain encoder (1.004 of `brotli -q 1` before, the
  same bytes now); sessions flush as brotli's `BROTLI_OPERATION_FLUSH` does.
- Added: `archivekodec-brotli-encoder` (JVM module `io.github.yuroyami.archivekodec.brotli.encoder`),
  which holds brotli qualities 2 to 11 and `BrotliEncoderCodecs.BROTLI`. The core depends on it,
  so `Codecs.BROTLI` takes every quality. `archivekodec-brotli` alone keeps the decoder and
  qualities 0 and 1 (`levels` 0..1); `BrotliOptions` or `LevelOptions` of 2 or more there throw
  `IllegalArgumentException` naming the add-on.
- Added: LZ4 levels 3 to 12 (`Lz4Options { level = N }`), LZ4HC's hash-chain parser (3 to 9)
  and optimal parser (10 to 12), each within 1% of `lz4 -N` on the Canterbury Corpus. Level 1,
  the default, is unchanged.
- Added: a test holds each encoder's output at each level to a CRC-64 on every platform, and the
  CI differential lane holds each encoder's size on the Canterbury Corpus, relative to its
  reference tool's, to `benchmarks/ratio-targets.json`.
- Added: each codec module's object has `register(registry)`, which adds the module's codecs and
  their ZIP, 7z and SquashFS method bindings to a registry. A ZIP reader with zstd is
  `ZipReader(source, ZstdCodecs.register(ZipReader.METHODS))`, in Java as in Kotlin. The
  umbrella's `Codecs.REGISTRY` is STORE plus every module's registration, so `Codecs.implemented`
  now lists the codecs module by module.
- Changed: a ZIP or 7z reader whose registry lacks a method names the artifact that decodes it
  and the registration to add, for example "ZIP method 93 (zstd) has no decoder in this reader's
  registry. It is in io.github.yuroyami:archivekodec-zstd: add that module and open with
  ArchiveOpenOptions { codecs = ZstdCodecs.register(<the reader's METHODS>) }, or use
  io.github.yuroyami:archivekodec, whose Codecs.REGISTRY has every module". `ZipStreamReader`
  says the same.
- Added: `ZipStreamReader` reads a ZIP forward from a non-seekable `ByteSource`, local header by
  local header, in a documented sequential profile: entries whose local header gives the sizes
  (ZIP64 included) with any method the registry binds, DEFLATE and Deflate64 entries sized by a
  data descriptor, and stored entries whose signed descriptor matches the data before it (as
  `ZipStreamWriter` and Info-ZIP `zip` writing to a pipe produce). Encrypted entries, other
  descriptor-sized methods and stubs before the first header are refused; Unix modes, attributes
  and comments, which only the central directory holds, are absent. A 128 MiB entry reads in a
  40 MiB heap, and a 5 GiB ZIP64 entry forward.
- Added: `EncoderSession.fullFlush()`, a flush after which nothing refers to the input before
  it: a DEFLATE full flush for DEFLATE, zlib, gzip and Deflate64, and a new independent frame or
  block for zstd, LZ4, xz, bzip2, lzop and framed Snappy. Other sessions throw
  `UnsupportedOperationException`.
- Fixed: the brotli session's `flush()` ends the pending meta-block and pads with an empty
  metadata meta-block, so everything written so far decodes, as the contract says; before, it
  wrote only meta-blocks already full.
- Fixed: `SevenZipReader` lists a folder whose files pass 2 GiB of output instead of refusing
  the archive, and streams such files to a sink; a folder above 2 GiB that does not stream
  (BCJ2) is refused when read whole.
- Fixed: the WinZip AES counter is 64 bits, so an AES entry above 64 GiB no longer decrypts to
  wrong data.
- Fixed: `ZipStreamWriter` writes a ZIP64 data descriptor for an entry of exactly 0xFFFFFFFF
  bytes, matching its central record.
- Fixed: `CpioStreamWriter` writes odc members up to 8 GiB, the field's limit, rather than 4 GiB;
  `TarStreamWriter` writes a time outside the ustar field as a pax `mtime` record instead of
  truncating it.
- Changed: the xz writer no longer copies its whole output to checksum the index.
- Changed: `ArchiveKodec.open` reads a TAR or cpio archive inside a compression layer forward when
  the layer decodes to more than 8 MiB: it lists in one decoding pass and reads an entry, or a
  `readEach` run, in another, holding the decoder's window and one header instead of the decoded
  archive. `open(source)` no longer reads a compressed source into memory first. Other inner
  formats, and TAR sparse members, are still decoded whole under `maxUncompressedBytes`. A
  128 MiB member of a `.tar.gz`, `.tar.xz`, `.tar.zst` or `.cpio.bz2` reads in a 40 MiB heap.
- Added: `CpioStreamSink` and `CpioStreamVisitor`, the push-side cpio parser, as `TarStreamSink`
  is for TAR.
- Added: `InitramfsReader(source, nameDecoder, limits, decoders)` reads compressed segments
  (gzip, bzip2, LZMA, xz, lzop, LZ4 legacy or frame, zstd) with the decoders of a `CodecRegistry`,
  as the kernel unpacks them; `InitramfsSegment.codec` names a segment's compression. Reading an
  entry decodes its segment again up to the entry. Without decoders, a compressed segment is
  refused as before.
- Added: `RandomAccessSink` in `archivekodec-archive-api`, a destination that takes writes at any
  offset for writers that fill in a header after its data, with `ByteArrayRandomAccessSink`,
  `sinkAt(offset)` for a sequential `ByteSink` into it, and `FileRandomAccessSink` in
  `archivekodec-io` on the JVM and Android.
- Added: `ArchiveReader.readEach(entries, limits, sinks)` writes the chosen entries in archive
  order, each to the sink `EntrySinks.open` gives (or skipped on null). A reader of solid data
  decodes each solid run once for the whole selection: 7z streams a solid folder, and a folder
  with BCJ (x86, ARM, ARM64, ARMT, PPC, SPARC, IA-64) or Delta filters, once, checking every
  file's CRC as it ends; CAB does the same for a folder above 8 MiB. The default goes entry by
  entry through `read(entry, sink, limits)`. `extract` in `archivekodec-io` runs on it, so
  extracting a solid archive decodes each folder once with memory bounded by the window; an
  entry that prompts for a password is still read alone, after its prompt.
- Changed: compressed RAR members stream, RAR5 and RAR 2.9 alike: the unpacker reads the packed
  data 64 KiB at a time and writes from its window, holding back only the output a pending
  RAR5 filter covers (at most half the dictionary). A 128 MiB RAR5 member reads in a 40 MiB heap,
  and RAR 2.9's 241 MB PPMd test member in 64 MiB. A new RAR 2.9 PPMd model, and a new unpacker,
  no longer coexist with the ones they replace.
- Changed: CAB LZX folders stream: the decoder reads a data block at a time and keeps the window
  (at most 2 MiB) and a frame, for whole reads too, which no longer hold the folder's packed data.
- Changed: reading an entry to a sink streams in more readers. TAR (sparse members included), ar,
  cpio and ISO 9660 copy stored data in pieces of at most a MiB; ZIP streams LZMA and PPMd members
  and decrypts ZipCrypto and WinZip AES on the way, checking a WinZip AES authentication code over
  the whole ciphertext before it decrypts anything. SquashFS streams a file block by block, WIM
  a resource chunk by chunk (its SHA-1 checked at the end), and CAB a file of a stored or MSZIP
  folder above 8 MiB through a window. 7z streams a non-solid folder of one decoder, with or
  without AES, and RAR streams stored members. A 128 MiB entry of each reads in a 40 MiB heap.
- Changed: Brotli streams both ways, so every built-in codec but raw Snappy now holds a window, a
  block or a model instead of the whole input. The Brotli session writes exactly what `compress`
  writes; the streaming decoder keeps the stream's window, at most 16 MiB, within `maxDecoderMemory`.
- Changed: PPMd streams both ways; the session holds the first MiB, since the model size depends
  on the input's below that, so it writes exactly what `compress` writes.
- Changed: `.lzma`, Unix compress and lzop encoders stream, and LZW, PackBits, PalmDOC and framed
  Snappy stream both ways. The LZW, compress, lzop and framed Snappy sessions write exactly what
  `compress` writes for the same input; the PackBits and PalmDOC sessions may break a run or a copy
  at a 64 KiB edge, which decodes the same. The `.lzma` session
  declares an unknown size and ends with an end marker, over a 4 MiB dictionary.
- Changed: Deflate64 and raw LZMA2 stream both ways, so `Decoder.decompress(ByteSource, ByteSink, ...)`
  and `Encoder.encoder(sink)` hold a window or a 2 MiB block instead of the whole input. Raw
  LZMA2 names no dictionary, so its streaming decoder keeps `maxDecoderMemory` of history (at most
  1 GiB) and refuses a match that reaches further back. A new CI check moves 128 MiB through every
  codec in a 40 MiB heap, with the codecs that still buffer listed as known gaps.
- Changed (development tooling): fuzzing covers every decoder and format of the registries (43
  targets, from 12), nightly and for 5 minutes each on pull requests that change library code;
  fixed findings run on every platform from `testResources@jvm/fuzz-regressions`. The core's
  tests also run in headless Chromium for JS and wasmJs, and on Android emulators at API 21 and
  the newest API.
- Docs: [the compliance matrix](docs/compliance.md) lists 133 format features and, for each, the
  tests that show it is read, written or refused; a test regenerates it and fails when it is stale.
- Added (development tooling): size probes (`size-probes/README.md`), four small programs built
  for the JVM through R8, Kotlin/JS through esbuild, wasmJs through wasm-opt, and linuxX64, with a
  CI check that fails when one grows by more than 5%. A zlib-only consumer pays 23 KB of dex.
- Fixed: `IsoReader` reads an empty file whose recorded location lies past the image's end, as
  bsdtar writes them, instead of refusing it as out of range. Found by the new differential lane,
  which runs 20 reference tools against ArchiveKodec both ways in CI.
- Fixed: a ZIP entry with no data whose MS-DOS directory attribute or Unix mode marks a directory is
  a directory, though its name does not end in "/", as Info-ZIP and libarchive read it. Found by the
  new conformance corpora (`conformance/README.md`): 505 files from xz, zstd, brotli, libarchive, Go
  and CPython, compared with the reference tools in CI.
- Changed (development tooling): the benchmarks time every codec of `Codecs.REGISTRY`, decoding and
  encoding at the levels of a small table, plus streams from the reference tools, with output size
  and JVM allocation per call, on the JVM, Kotlin/JS, Kotlin/Wasm and linuxX64. The CI gate divides
  times by a calibration workload and fails an operation beyond 2.5x its baseline time, or a platform
  whose geometric mean is 15% slower, after one re-run of the failures. It was a 10x gate. A new
  corpora suite times the Canterbury files, 10,000-entry ZIP and TAR archives, and PNG and PDF
  streams. See `docs/benchmarks.md`.
- Changed: `Codec` is now the union of two new interfaces, `Decoder` and `Encoder`. Existing
  codecs and callers compile unchanged. `CodecRegistry` registers the two halves separately:
  `withDecoder`, `withEncoder`, `decoder(id)` and `encoder(id)`, plus `CodecRegistry.EMPTY` and
  `plus` to compose registries. For a built-in codec, `decoder(id)` returns its decoding half, so
  a reader that holds it no longer keeps the encoder.
- Changed: a `ZipReader` made without a registry decodes only ZIP's own methods, STORE, DEFLATE
  and Deflate64 (`ZipReader.METHODS`). A bzip2, LZMA, zstd, xz or PPMd member then throws
  `ArchiveUnsupportedException` that names the method and says to pass `Codecs.REGISTRY`.
  `ArchiveKodec.open` still reads every method. The listing still names those methods.
  `ArchiveOpenOptions.codecs` is now nullable and defaults to null, which means each reader's
  own methods. A consumer that reads only ZIP no longer keeps every codec.
- Changed: each format owns its detection. Every reader has a public descriptor, such as
  `TarReader.FORMAT` and `ZipReader.FORMAT`, with its own header probe; ZIP's footer search is
  ZIP's fallback probe (`FormatSpec.fallback`). `FormatRegistry` gains `EMPTY`, `of`, `plus` and
  `detect`, which runs the fallback probes after `sniff`. A registry of chosen formats, such as
  `FormatRegistry.of(TarReader.FORMAT)`, runs only their probes. `FormatSpec.byHeader`,
  `FormatSpec.layer` and `FormatSpec.recognized` describe header-matched containers, compression
  layers and reader-less streams. `Magic` runs the default registry's header probes and returns
  the same answers as before. `Formats.REGISTRY.formats` now lists descriptors in
  detection order, ISO 9660 and TAR first.
- Added: the first modules split from the core, each published on its own:
  `archivekodec-base` (the codec and method contracts, registries, byte sources, checksums,
  limits, path checks, the crypto provider API and the exceptions), `archivekodec-flate`
  (DEFLATE, Deflate64, gzip, zlib), `archivekodec-archive-api` (the reader contract, format
  descriptors and registries) and `archivekodec-unix` (TAR, ar, cpio). `archivekodec` depends on
  all four and exports them, so its consumers see the same API. A consumer of
  `archivekodec-flate` alone gets no archive reader and no other codec. Each JVM jar has its own
  `module-info`, and no two share a package. Helpers the modules share are public and marked
  `InternalArchiveKodecApi`.
- Changed: packages now follow the modules that the library is split into. Moved, old package to new:
  - `ArchiveException` and its subclasses `ArchiveFormatException`, `ArchiveSizeException`,
    `ArchiveUnsupportedException`, `ArchiveIOException`, `ArchiveClosedException`,
    `ArchivePasswordException` and `ArchiveAuthenticationException`, and
    `ExperimentalArchiveImplementation`: `io.github.yuroyami.archivekodec` to
    `io.github.yuroyami.archivekodec.base`. Deprecated Kotlin aliases stay in the old package;
    Java and Swift name the new one.
  - `Codecs`: `codec` to the root package.
  - `Magic`: `archive` to the root package.
  - `CodecRegistry.DEFAULT` is now `Codecs.REGISTRY`, and `FormatRegistry.DEFAULT` is now
    `Formats.REGISTRY`, in the root package. `CodecRegistry.byFormat` is removed; use
    `Codecs.byFormat`.
  - `CryptoProvider.DEFAULT` is now `BuiltInCryptoProvider`, a public object in
    `io.github.yuroyami.archivekodec.crypto.builtin`. `ArchiveOpenOptions.crypto` is now
    nullable and defaults to null, which means the built-in provider.
  - `PathGuard.isRootDirectory(entry)` is now an extension in the `archive` package; import
    `io.github.yuroyami.archivekodec.archive.isRootDirectory`. `PathGuard` itself gains
    `isRootDirectory(entryName, isDirectory)`, which Java and Swift call instead.
  - `FormatSpec.withDefaultCodecs` is public.
- Added: `InternalArchiveKodecApi`, an opt-in marker for declarations that are public only so
  that ArchiveKodec's modules can share them. They carry no compatibility promise.
- Changed: a ZIP member of a method other than STORE and DEFLATE streams through the decoder
  registered for it, such as a custom zstd decoder, when no method binding owns the method. It
  was decoded in memory unless the decoder was the built-in one.
- Added: `MethodDecoder` and `MethodInput`, a contract for one wire method of one format, such
  as ZIP's method 14 or 7z's coder `030101`. It carries the format's own framing, the coder
  properties and the expected size. `CodecRegistry.withMethod` binds one and `method` resolves
  it. The ZIP, 7z and SquashFS readers resolve their methods there, so they no longer call
  codec internals.
- Changed: a `SevenZipReader` made without a registry decodes only 7z's own coders: Copy, LZMA,
  LZMA2, the branch filters, Delta and AES (`SevenZipReader.METHODS`). A DEFLATE, Deflate64,
  bzip2 or PPMd coder then throws `ArchiveUnsupportedException` that says to pass
  `Codecs.REGISTRY` in `ArchiveOpenOptions.codecs`. `ArchiveKodec.open` still reads every
  coder.
- Fixed: `ArchiveKodec.open` decodes a compression layer with the decoder in
  `ArchiveOpenOptions.codecs` when that registry has one. It used the built-in decoder always.
- `archivekodec-io` depends on kotlinx.coroutines 1.12.0-rc01, up from 1.11.0.
- Build. ArchiveKodec now builds with Kotlin 2.5.0 (up from 2.4.21) and the Kotlin Toolchain 0.15.0.
  What changes for consumers:
  - The `watchosArm32` target is gone, because Kotlin 2.5.0 no longer builds it. The other watchOS
    targets stay.
  - The klibs for Apple, Linux, Windows, Android Native, JS and Wasm now have ABI version 2.5.0, so a
    project that uses them needs Kotlin 2.5.0 or newer. The JVM and Android artifacts still work
    with Kotlin 2.4.

## 0.2.0 - 2026-11-21

Not yet run under the nightly fuzzer, which starts with this release; its findings go into
0.2.1. Solid RAR4 archives are not yet tested against archives that RAR wrote.

- Fixed: the zstd, xz, `.lzma`, LZMA2 and lzip encoders no longer declare a window or dictionary
  that grows with the input. zstd frames need a window of at most 8 MiB, the most RFC 8878 asks a
  decoder to support; `compress` wrote one frame whose window was the whole input, which
  `zstd -d` refused past 128 MiB and browser and embedded decoders may refuse past 8 MiB. The
  LZMA writers declare at most 8 MiB, the dictionary of `xz -6`, instead of up to 64 MiB. Their
  output is read by any conforming decoder without flags, a streamed decode of it needs at most
  an 8 MiB window, and the encoders' match chains stop at 32 MiB. Input up to 8 MiB gives the
  same bytes as before.
- Docs: [Compression ratios](docs/compression.md#compression-ratios) gives every encoder's size on
  the Silesia Corpus next to the reference tools, and [Memory](docs/compression.md#memory) what
  each codec holds; `scripts/compression-ratios.py` reproduces both, and
  `scripts/fetch-silesia.sh` now checks each file's SHA-256.
- `ZipStreamWriter` writes a ZIP to a `ByteSink` entry by entry, reading each file from a
  `ByteSource`, so the archive no longer has to fit in memory and can pass 4 GiB. Files get a
  data descriptor, and ZIP64 fields where a size, an offset or the entry count needs them.
  It takes the settings `ZipWriter.FileSpec` takes, except encryption, and writes the same
  metadata; after a failure part-way through an entry or `finish`, every later call throws
  that failure again. `ZipWriter`'s output is unchanged. A test writes and reads back a ZIP larger than
  a 32 MiB JVM heap through that heap, and another an entry past 4 GiB.
- Fixed: the PalmDOC decoder checks the compression ratio before its output grows, against
  the input read so far, instead of once at the end.
- Fixed: `extract` in `archivekodec-io` reports a sink that cannot be opened, such as one in a
  missing directory, as an `ArchiveIOException` and passes it to `onFailure`; the IO exception
  escaped raw before. The README and Files examples now create parent directories.
- Behaviour change: a sparse member's holes now count against the ratio limit. A sparse TAR
  member or SquashFS file with holes is measured against the larger of its stored bytes and the
  whole archive (the SquashFS image's used bytes). A 10 KB SquashFS image of one fully sparse
  file allocated up to 2 GiB under any ratio limit, and a 1.5 KB TAR of a GNU sparse member
  that stores nothing 16 MiB; both are now refused under the default 10,000:1. Sparse files in
  ordinary archives still read.
- Behaviour change: an entry too large for one `ByteArray` (exactly 2^31 bytes passes the
  default 2 GiB output limit) failed with `ArchiveFormatException` in TAR, ar, cpio, RAR, ZIP
  stored entries, ISO 9660 and SquashFS. It now fails with `ArchiveSizeException`, as
  `ArchiveReader.read` documents, naming the entry and its offset. A declared structure, such
  as a header or a table, that large stays a format error. `ArchiveSizeException` takes
  `offset`, `entryName` and `cause`, as the other archive exceptions do.
- Fixed: a 7z header could demand gigabytes before any limit: each folder's substream count was
  bounded by the header's size, but not their sum, so a 64 KB header could ask for 480 million
  sizes (3.8 GB), and a larger one overflowed the count to a `NegativeArraySizeException`. Every
  substream is a file, so the total now answers to `maxEntries` before anything is allocated,
  and a total past `Int.MAX_VALUE` is refused.
- Fixed: `IsoReader` allocated a file's declared size before checking that its extents lie in
  the image: a 40 KB image could allocate 2.1 GB. Every extent is checked first.
- Fixed: `SquashfsReader` built the whole fragment table from the superblock's u32 count, 16
  bytes per fragment, up to 1024 times the image size, and from 2^30 fragments the count
  overflowed an `Int`. It now reads only the metadata block that holds the fragment it needs.
- Fixed: `TarReader` read a GNU long name or long link record whole, at any size up to 2 GiB.
  Above 1 MiB, the stream readers' cap, it is now refused with `ArchiveFormatException`.
- Fixed: a wrong password on an encrypted 7z folder without a folder CRC, a stored one for
  example, failed the file's CRC-32 with `ArchiveFormatException`. It is now an
  `ArchivePasswordException`, as for other wrong passwords.
- RAR 2.9 decompression: the compressed members RAR 3.x and 4.x write now read, with LZ77 and
  PPMd blocks, solid archives, and filters, both RAR's standard ones and bytecode for its
  virtual machine, which runs under an instruction budget. Ported from XADMaster with the
  permission of its copyright holders (reference/REFERENCES.md). Checked against libarchive's
  RAR test archives by CRC-32, including with the x86 filter run as bytecode. Solid RAR4
  archives are not yet tested against archives that RAR wrote. A read that resumes a solid
  stream answers to its own `maxDecoderMemory` for any PPMd model a later block starts, and
  restarts the stream when the model already held is larger than that.
- Entry metadata (#154, owner decision 3). `ArchiveEntry` adds `lastModified`, `lastAccessed`,
  `created` and `statusChanged` as `ArchiveTime` (seconds and nanoseconds), `uid`, `gid`,
  `ownerName`, `groupName`, `deviceMajor`, `deviceMinor`, `windowsAttributes`, `xattrs` and
  `type` (`EntryType`). TAR, cpio, ZIP, 7z, RAR, WIM, CAB, SquashFS and ISO 9660 fill what they
  store; [Reading](docs/reading.md#entry-metadata) has the table. `lastModifiedEpochSeconds`
  stays, as a whole-second view. `TarReader` now lists devices and FIFOs, which it skipped, and
  `extract` skips devices, FIFOs and sockets instead of writing them as empty files.
  SquashFS owners and device numbers read as absent from a damaged table, but a failure of the
  source while reading them fails the listing, and a retried listing reads them again.
- Fixed: `extract` selects each entry by its own listing slot. Of two members with identical
  metadata (two TAR members `notes` with different data), passing one extracted both.
- Fixed: the platform inflater stops at the smaller of the size limit and the input size times
  the ratio limit. A 64 KB stream of zeros under a 10:1 ratio limit allocated 320 MiB before
  it was rejected.
- Fixed: a preview read (`InflateOptions.stopAfterBytes`) checks the size and ratio limits
  first, so it never returns more than they allow.
- Fixed: a CAB read that fails while decoding a folder no longer breaks the next read of the
  folder cached before it with a `NullPointerException`.
- Fixed: an ISO 9660 listing that failed, for example on an IO error, can be retried. The retry
  failed with "directory is reached twice".
- Fixed: the JavaScript `compress` applies the level to `deflate`, `zlib` and `gzip` whatever
  the case of the codec name.
- Fixed: `extract` reports a total of -1 when an entry's size is unknown, instead of a sum that
  counted -1 sizes.
- The npm package that `scripts/js_package.py` writes is named `archivekodec`, since npm refuses
  capitals in new package names.
- Fixed: a solid RAR5 read that failed part way (an IO error, a size limit) no longer makes
  the next read resume past the member it never decoded. A kept RAR5 window is reused only under
  limits that allow it, and a RAR link is checked against its target's size.
- Fixed, small inputs that reserved large outputs before a limit could reject them: CAB folders
  whose files claim more than their data blocks, RAR5 compressed members without data, SquashFS
  block lists that point outside the image, chained 7z coders measured against another coder's
  output, LZW and PackBits with a large `expectedSize`, and HUFF/CDIC phrases, which now also
  check the ratio and keep at most `maxDecoderMemory` of decoded phrases.
- `maxDecoderMemory` also bounds the bzip2 block table and LZMA literal tables with lc + lp
  above 4. A 7z read served from the folder cache checks the ratio limit as well.
- **Breaking for Java:** each built-in codec is its own object, so referencing one no longer
  initializes the other 17, and a shrinker keeps only the codecs a program uses. `Codecs.GZIP`
  and the others are now static getters (`Codecs.getGZIP()` from Java) instead of fields.
  Kotlin and Swift source is unchanged.
- The JavaScript facade (`JsExports.kt`) moved from the core into the `archivekodec-js` module.
  A Kotlin/JS program that depends on the core no longer keeps the facade's exports. The npm
  module that `scripts/js_package.py` assembles exports the same functions as before.
- `Crc32` and `Adler32` use `java.util.zip` on the JVM and Android, which runs as an intrinsic.
  On 64 KiB of text, CRC-32 went from 1.3 GB/s to 58 GB/s and Adler-32 from 1.9 GB/s to
  22 GB/s on the benchmark machine. Other platforms keep the table code.
- `extract` takes `maxTotalBytes`, a budget for all entries together, checked against the
  listed sizes first and before every write, and `onFailure`, called with an entry and its
  error after a failed entry's sink is closed, so a partial file can be deleted.
- The cpio reader reads old binary cpio (`cpio -H bin`) in both byte orders, which it used to
  refuse. An initramfs reader still refuses it, as the kernel does.
- `ZipEncryption.insecureZipCrypto` writes PKWARE's traditional ZIP encryption for readers that
  support nothing else. `ZipEncryption.scheme` names the scheme a `ZipEncryption` writes.
- `CpioWriter.Dialect.ODC` writes POSIX odc cpio, which GNU cpio lists and extracts.
- `ArWriter.NameStyle.BSD` writes long ar names inline as BSD and macOS `ar` do.
- The Deflate64 encoder uses the 64 KiB window, distance codes 30 and 31 and matches up to
  65,538 bytes, instead of writing plain DEFLATE. 7-Zip decodes its output.
- The pure encoders are deterministic across platforms: `GoldenEncoderTest` pins the size and
  CRC-32 of every codec's output, and of DEFLATE at every level and strategy, on every target.
- `ArchiveKodec.open` removes one layer of bzip2, xz, zstd, LZ4 or framed Snappy as well as
  gzip, so `.tar.xz` and `.tar.zst` open in one call. The layer is still decoded whole; bounded
  memory comes with streaming.
- Added lzip (`.lz`): `Codecs.LZIP` decodes concatenated members and checks every trailer, and
  encodes one member; the sniffer detects it and `open` removes it like the other layers. The
  lzip tool reads our output, and we read its output, single and multi-member.
- Added Unix compress (`.Z`): `Codecs.COMPRESS` decodes 10- to 16-bit LZW in either block
  mode and encodes 16-bit block mode, and `open` removes it like the other layers. ncompress 5.0
  reads our output, and we read its output at every width from 10 to 16. Streams whose widest
  code is 9 bits are refused, since how ncompress changes width there is not pinned down.
- Added lzop (`.lzo`) and an LZO1X encoder: `Codecs.LZOP` reads LZO1X blocks with every
  checksum option and writes greedy LZO1X blocks, and `open` removes it like the other layers.
  lzop 1.04 reads our output, and we read its output at levels 1 and 9 and with CRC-32 checks.
- xz and 7z decode the PowerPC, IA-64, ARM, ARM-Thumb, SPARC and ARM64 branch filters, and x86
  with a start offset. xz 5.4.5 and 7-Zip output with each filter decodes byte for byte. RISC-V
  and BCJ2 are still refused.
- LZ4 decodes legacy frames (`lz4 -l`, the Linux kernel's format), alone or mixed with standard
  and skippable frames, instead of refusing them.
- `Bzip2Options` sets the bzip2 block size level, 1 to 9, as `bzip2 -1` to `-9` do. bzip2 1.0.8
  reads every level, and our output is a little smaller than its own at levels 1, 5 and 9.
- Streaming on both sides. `ByteSource` is the input side of `ByteSink`; `Codec.decompress(source,
  sink, limits)` and `Codec.encoder(sink)` (an `EncoderSession` with `write`, `flush` and
  `finish`) stream DEFLATE, zlib and gzip in fixed memory, and fall back to buffering for the
  other codecs. `TarStreamWriter`, `TarStreamReader` and `TarStreamSink` write and read TAR
  entry by entry, so a `.tar.gz` larger than memory is written and read in a 32 MiB heap, as
  a test checks. bzip2 streams too: the decoder reads its input as it decodes, and an encoder
  session writes each full block as its own stream, which every bzip2 decoder joins. xz
  streams: the decoder slides a window of the block's dictionary over its output and streams
  the delta filter, and the encoder session writes 2 MiB blocks. `.tar.gz`, `.tar.bz2` and
  `.tar.xz` larger than a 32 MiB heap are written and read in it, as tests check. zstd
  decodes from a source too, through a window of the frame's window size, with a running
  content checksum; zstd, LZ4 and lzip encoder sessions write one frame or member per chunk.
  LZ4 decodes from a source one block at a time, keeping 64 KiB of history for linked blocks.
  lzip and `.lzma` decode from a source through a window of the dictionary, which
  `maxDecoderMemory` bounds.
  Unix compress decodes from a source in the memory of its code table, and lzop one block at
  a time.
  `ZipReader.read(entry, sink)` reads DEFLATE and Deflate64 input as it decodes, so a member
  whose compressed data is larger than the heap streams through it, as a 32 MiB test checks.
  bzip2, zstd and xz members stream the same way, and ZIP method 95 (xz) now reads.
  `ArStreamWriter` and `ArStreamReader` write and read Unix `ar` member by member, the reader
  listing what `ArReader` lists and refusing thin archives.
  `CpioStreamWriter` (newc and odc) and `CpioStreamReader` (newc, crc, odc and old binary) do the
  same for cpio, checking crc sums as bodies pass, read or skipped.
  The stream readers and `TarStreamSink` are fail-stop: once a call throws, every later one
  rethrows that failure, since a forward-only reader cannot tell where the next header starts
  after a refused or damaged member. To list past unsafe names, turn `rejectUnsafeNames` off
  and check names yourself. The one exception is an entry larger than `maxUncompressedBytes`,
  which `read` and `data()` refuse before consuming anything, so `next()` skips it. The stream
  writers are fail-stop too once a call has written part of an entry, while a refused argument
  or name leaves them usable; they refuse a data source that returns 0 bytes, or more than
  asked. `ArStreamReader` reads a GNU `//` name table as it arrives, up to 16 MiB. The last
  part of a streamed DEFLATE, zlib or gzip decode, up to 1 MiB, answers to the ratio limit like
  the rest, measured from the start of the stream across gzip members.
- Corrected KDoc: the xz filters, `ZipReader`'s default methods, `FormatRegistry.DEFAULT`, the
  exceptions of `ArchiveReader.read`, what ZIP streams, `nameDecoder` for 7z and WIM, and others.

- **Breaking:** the library is renamed from KiteArchive to ArchiveKodec. The artifacts are
  `io.github.yuroyami:archivekodec` and `io.github.yuroyami:archivekodec-io`. The packages
  start with `io.github.yuroyami.archivekodec`, and the `KiteArchive` object is now
  `ArchiveKodec`. Version 0.1.0 stays on Maven Central under the old name,
  `io.github.yuroyami:kitearchive`.

- Image and e-book codecs. `Lzw` decodes and encodes LZW in the forms of PDF and TIFF (codes
  packed most significant bit first, early change), GIF (least significant bit first, a
  minimum code size of 2 to 8) and the old-style TIFF LZW that libtiff reads, set through
  `LzwOptions`. `PackBits` covers TIFF's PackBits and PDF's `RunLengthDecode`. `PalmDoc`
  decodes and encodes the LZ77 of PalmDOC and MOBI text records, and `HuffCdic` decodes MOBI's
  HUFF/CDIC records. All four take an expected size, keep the bytes before damage on request
  (`DecodeResult`) and honor `ArchiveLimits`. LZW, PackBits and PalmDOC are also registered
  codecs (`Codecs.LZW`, `Codecs.PACKBITS`, `Codecs.PALMDOC`). `HuffmanCode` builds
  length-limited canonical Huffman codes, the builder the DEFLATE, bzip2 and brotli encoders use.

- Platform zlib on the JVM and Android. `InflateOptions.usePlatformInflater` decodes raw
  DEFLATE and zlib with `java.util.zip.Inflater`, and steps aside to the pure decoder on
  damage, a limit, trailing data, a dictionary or a block listener, so results and errors stay
  the same. `DeflateOptions.usePlatformDeflater` encodes with `java.util.zip.Deflater`. Both
  are off by default, and other platforms ignore them.

- Prefix reads. `InflateOptions.stopAfterBytes` stops a raw DEFLATE or zlib decode after that
  many output bytes, and `InflateResult.isStopped` says so; `isComplete` is false for a
  stopped decode. `ArchiveReader.readPrefix(entry, maxBytes)` returns the start of an entry in
  every format. ZIP stops decoding stored, DEFLATE and Deflate64 entries once it has the bytes.

- ZIP reading. `ArchiveOpenOptions.crcPolicy` set to `CrcPolicy.LENIENT` returns an entry whose
  CRC-32 does not match and tells `crcMismatchListener`; ZipCrypto entries stay strict.
  `ZipReader.verify(entry)` checks an entry's CRC-32 without keeping its bytes.
  `ArchiveReader.entry(name)` finds an entry by its exact name; when two share it, the last
  wins, in every facade (the JS `read(name)` returned the first), and
  `ArchiveLimits.rejectDuplicateNames` makes every reader refuse a listing that repeats a name
  other than a directory's. An entry whose sizes and CRC-32 appear only in the data descriptor after its data now
  reads: it lists with a size and compressed size of -1 and no CRC-32, and a read finds its
  end in the data, without reading past the next local header.
  `ArchiveNameDecoder.UTF8_OR_CP437` reads valid UTF-8 names as UTF-8 and other names as CP437.

- Changed: two ZIP directory records that point at one local header now read the same bytes
  when they agree on the method, flags and sizes. Before, such an archive threw
  `DecompressionBombException`. Records that disagree throw `ArchiveFormatException`, and
  data that starts inside another entry's data is still refused.

- Changed: the ZIP reader finds the end record of an archive without a comment from its last
  22 bytes, where it read the last 64 KiB before. A damaged region in that span no longer
  hides the whole archive. Bytes in a comment that frame like an end record are skipped when
  an earlier end record has a directory that checks out; before, they gave an empty archive.

- Build. The project now builds with the Kotlin Toolchain (`./kotlin`) instead of Gradle,
  with Kotlin 2.4.21 and Android compileSdk 37. The move to the Kotlin Toolchain does not
  change the published coordinates or the klib names. What changes for consumers:
  - The JVM jars of `archivekodec` and `archivekodec-io` carry a `module-info.class`
    instead of an `Automatic-Module-Name` manifest entry. The module names stay the
    same, and the module path sees explicit modules.
  - The Android AAR holds the same classes as the JVM jar, and has no ABI reference of
    its own: the JVM reference covers its classes.
  - The JavaScript module is assembled from one `.mjs` file per source file, with an
    entry file of the old name, `ArchiveKodec-KMP-archivekodec.mjs`, and its `.d.mts`.
  - The API reference covers the common code of each module, plus the Apple and
    JavaScript functions of the core.
  - The Wasm platform artifacts end in `-wasmjs` and `-wasmwasi` (for example
    `archivekodec-wasmjs`). The Kotlin Gradle plugin used `-wasm-js` and `-wasm-wasi`.
    A consumer that depends on the root coordinates is not affected, because Gradle finds
    the platform artifact through the module metadata.
  - The `-javadoc.jar` of each publication is a placeholder that holds a README, not the
    Dokka HTML. The API reference is on the documentation site. The POM has no
    `inceptionYear`.
  - The JS and Wasm klibs carry no `jsOutputName`. A Kotlin/JS app that depends on them
    names their output files after the klib, not `ArchiveKodec-KMP-archivekodec.mjs`.

- Swift. Every Apple target now builds a framework, gathered into the
  `ArchiveKodecKit` and `ArchiveKodecIo` XCFrameworks; `integration-tests/swift-package/package.py`
  zips them and writes a Swift package (local paths, or a hosted URL with checksums).
  Breaking for Swift and Objective-C: the core framework is renamed from `ArchiveKodec`
  to `ArchiveKodecKit`, so `import ArchiveKodecKit`. Kotlin/Native shortens a framework
  name with three or more capitals to its capitals, so Objective-C names take the `AKK`
  prefix (`AKI` in `ArchiveKodecIo`); the `ArchiveKodec` type kept its name. On Apple platforms
  `ArchiveKodec` gains `NSData` overloads (`compress`, `decompress`, `open`, `read`)
  and `data(bytes:)`/`bytes(data:)` conversions, so Swift passes `Data` directly.

- JavaScript and TypeScript. The JS build is now an ES module with generated TypeScript
  declarations, and exports a facade in the `io.github.yuroyami.archivekodec.js` package:
  `gzip`/`gunzip`, `deflate`/`inflate`, `zlib`/`unzlib`, `lz4`/`unlz4`, `compress`,
  `decompress`, `decompressAny`, `sniff`, `open` (returning an `Archive` of `Entry`
  objects), `zip` and `version`. Bytes are `Int8Array` and sizes are numbers.
  `scripts/js_package.py` builds the module, and `integration-tests/js-consumer/run.py`
  runs JavaScript and strict TypeScript consumers against it.
  Kotlin/JS consumers of the klib are unaffected, apart from the new package.

- Links. `ArchiveEntry` gains `isSymbolicLink`, `isHardLink` and `linkTarget`; a symlink
  `unixMode` implies `isSymbolicLink`. TAR now lists symbolic links (reading as their target)
  and hard links (reading as the member they name), following GNU long link names and pax
  `linkpath`; ISO 9660, SquashFS and RAR5 report link targets. `PathGuard.resolveLink`
  resolves a link target against the link's directory and refuses one that leaves the root.
  `extract` skips symbolic links unless given `onLink`, and writes hard links as files.

- Breaking: `ArchiveLimits.maxNestingDepth` and its builder setting are removed. No code
  read them: no API opens an archive found inside another, and `extract` does not either.
  Delete the setting from limits you build.

- Extraction. `suspend fun ArchiveReader.extract(entries, limits, progress, passwords, into)`
  in `archivekodec-io` writes a chosen set of entries to sinks in listing order, so solid
  blocks decode once, reports progress through `ProgressSink`, stops when its coroutine is
  cancelled, and asks for passwords through `PromptedPasswords`, a suspending prompt.
  `ArchiveReader.read(entry, sink, limits)` reads an entry into a `ByteSink`; ZIP streams its
  stored, DEFLATE and Deflate64 members. `archivekodec-io` now depends on kotlinx-coroutines.

- Streaming decompression. `Codec.decompress(data, sink, limits)` writes the output to a
  new `ByteSink` in chunks and returns the byte count. DEFLATE, Deflate64, zlib and gzip
  stream, holding about 1 MiB of output plus a 64 KiB window, so the output can be larger
  than memory; other codecs keep the buffered default. Limits are checked before every
  write. `archivekodec-io` adds `Codec.decompress(source, sink, limits)` and
  `Codec.compress(source, sink)` for kotlinx-io `RawSource`/`RawSink`.

- Faster decoding, mostly on Kotlin/JS. LZ4 and Snappy decode loops work out their limit
  budget once per block and keep to Int arithmetic (Long is emulated on Kotlin/JS), and
  the shared output builder skips its growth check when there is room: on Node, LZ4 text
  decodes about 29 times faster, Snappy text about 8 times. Inflate copies repeated
  patterns by doubling, so run-heavy streams decode about 6 times faster, and reserves the
  input's size up front, so stored and incompressible streams decode without growth copies;
  inflate is now within 1.7 times of `java.util.zip` on every benchmark corpus.

- `FileRandomAccessSource` in `archivekodec-io` opens an archive from a file path and reads
  it on demand through a small page cache, so seekable archives larger than memory (ZIP,
  TAR, 7z and the like, but not a compressed layer such as `.tar.gz`, which `open` decodes
  whole) can be listed and read: `RandomAccessFile` on the JVM and Android, POSIX `pread` on Apple, Linux and
  Android native, `ReadFile` on Windows, Node's `fs` on Kotlin/JS and Kotlin/Wasm (JS).
  Browsers and WASI refuse it with `ArchiveUnsupportedException`.

- RAR5 decompression. `RarReader` now reads compressed RAR5 members of every method,
  including solid archives (members read in listing order decode the stream once) and the
  delta, x86 E8/E8E9 and ARM filters, checked against their CRC-32. The window follows the
  declared dictionary, capped by the stream's size and refused above
  `ArchiveLimits.maxDecoderMemory`.

- RAR reader. `RarReader` lists RAR4 and RAR5 archives (names including RAR4's compact
  Unicode form, sizes, times, Unix modes, encryption) and reads stored members with
  their CRC-32 checked; RAR5 symbolic links read as their target and hard links as the
  file they name. Compressed, encrypted and multi-volume members, and archives with
  encrypted headers, are refused on read with the reason. `ArchiveKodec.open` now opens
  archives the sniffer names RAR.

- SquashFS reader. `SquashfsReader` and `ArchiveFormat.SQUASHFS` read SquashFS 4.0 images
  compressed with gzip, LZMA, LZO (a new LZO1X decoder), xz, LZ4 or zstd: files with their
  tail fragments and sparse blocks, directories, symbolic links (read as their target),
  hard links, devices, FIFOs and sockets, with their modes and times. `ArchiveKodec.open`
  and the sniffer recognise the `hsqs` signature. The custom-format examples in the README
  and tests now use other identifiers, since `squashfs` is built in.

- WIM reader. `WimReader` and `ArchiveFormat.WIM` read Windows images that are
  uncompressed or compressed with XPRESS Huffman or LZX, finding file data by SHA-1 so
  identical files share one resource, and checking everything read against its SHA-1. A
  WIM with several images lists each under its index (`1/`, `2/`). LZMS, solid resources
  and data in other parts of a split WIM are refused on read. `ArchiveKodec.open` and the
  sniffer recognise the `MSWIM` signature.

- CAB reader. `CabReader` and `ArchiveFormat.CAB` read Microsoft cabinets with stored,
  MSZIP and LZX folders, verifying data block checksums and decoding each folder once for
  all its files (an LZX folder only as far as the files read need). Quantum folders, and
  files continued from or into another cabinet of a set, are listed but refused on read. `ArchiveKodec.open` and the sniffer recognise the
  `MSCF` signature.

- ISO 9660 reader. `IsoReader` and `ArchiveFormat.ISO9660` read CD/DVD images, preferring
  Rock Ridge names, modes, times and symlinks, then Joliet, then plain names; relocated
  Rock Ridge directories appear at their real place, multi-extent files are joined, and
  associated files are skipped. `ArchiveKodec.open` and the sniffer recognise images by
  the `CD001` signature at byte 32769.

- Encoder options. `DeflateOptions` sets zlib's levels 0 to 9 (greedy at 1 to 3, lazy at
  4 to 9), strategies (filtered, Huffman-only, RLE, fixed), 9 to 15 window bits and a
  preset dictionary, for `Deflate.encode`, `Zlib.compress`, `Gzip.compress` and ZIP
  entries. zlib writes FDICT, and `Zlib.decompress` and `Inflate.inflate` take the
  dictionary to read it. `Lz4Options` sets the LZ4 block size, checksums, content size
  and linked blocks. `Codec.compress(data, options)` passes either through. The default
  is now zlib's level 6 with lazy matching, so default DEFLATE output changes; sizes
  match zlib's within bytes at levels 1, 6 and 9, and level 1 encodes about five times
  faster than the old fixed encoder.

- The DEFLATE encoder (also behind gzip, zlib and `ZipWriter`) now writes blocks of
  16,384 symbols, each stored, fixed or dynamic, whichever is smallest, and keeps its
  match chain in a ring over the 32 KiB window. Working memory no longer grows with the
  input (16 MiB of text allocates 9 MB instead of 111 MB), random data is stored rather
  than inflated, and mixed input compresses within 0.1% of zlib level 6. Output bytes
  change for inputs longer than one block.

- Decoder options. `InflateOptions` relaxes the checks of raw DEFLATE and zlib one at a
  time: `allowTrailingData` ignores bytes after the stream, `verifyChecksum = false`
  leaves zlib's Adler-32 unread, and `keepPartialOutput` returns the output decoded
  before a damaged or cut-short part instead of throwing. `sizeHint` guides the size of
  the output buffer, `onBlock` runs before each block (throw from it to stop a decode),
  and `dictionary` and `limits` work as in the other overloads.
  `Inflate.inflate(input, options)` and `Zlib.decompress(input, options)` take the
  options, also for a range of an array (`input, offset, length, options`) that is read
  in place. They return an `InflateResult`: the output, the count of input bytes that the
  stream took, and the failure if one was kept. The overloads without options decode as
  before.

- The DEFLATE encoder joins neighbouring stored blocks. Data that does not compress now
  costs 5 bytes for each 65,535 bytes instead of 5 bytes for each block: 85 bytes
  instead of 320 for 1 MiB of random data. Output bytes change for such inputs.

- Fixed: the DEFLATE encoder repeated its match search when a short match lay exactly one
  window (32,768 bytes) back. Input with many such matches was about 100 times slower
  at level 9: 1 MiB took 2.6 s instead of 25 ms. The output was valid.

- Fixed: `ZipReader.read(entry, sink)` used the built-in codec when the `CodecRegistry`
  of the reader replaced STORE, DEFLATE or Deflate64. The call now decodes through the
  registered codec, as `read(entry)` does.

- Docs: the text of `ArchiveLimits.maxCompressionRatio` said that the default cannot
  reject a valid stream of any codec. That holds for DEFLATE, gzip, zlib, LZ4, Snappy
  and STORE only. A valid Deflate64, bzip2, zstd or brotli stream can pass 10,000:1,
  and the text now says so.

- Encrypted archives. ZIP reads ZipCrypto and WinZip AES (AE-1 and AE-2, 128 to 256
  bits) and writes WinZip AES through `ZipWriter.write(files, ZipEncryption(password))`;
  the 7z reader decrypts AES-256 data and encrypted headers. Passwords come from the new
  `ArchiveOpenOptions.password` (`ArchivePasswordProvider`). AES comes from
  `ArchiveOpenOptions.crypto`, which defaults to the built-in `CryptoProvider.DEFAULT`, so
  encrypted archives work on every target, JS and Wasm included. The built-in AES is a
  constant-time port of BearSSL's AES, with HMAC-SHA1, PBKDF2 and the operating system's
  secure random generator. WinZip AES tags are verified before any decompression. New
  `ArchiveEntry.encryption`, `ArchiveEncryption`, `ArchivePasswordException`,
  `ArchiveAuthenticationException`, and `ZipReader` and `SevenZipReader` constructors that
  take `ArchiveOpenOptions`. In the JS module, `open` takes a password, and `zip` takes a
  password and a key size.
- New optional artifact `archivekodec-crypto`: `CryptographyKotlinProvider`, in the package
  `io.github.yuroyami.archivekodec.crypto.platform`, runs the platform's AES through
  cryptography-kotlin. It is faster where the processor has AES instructions, and builds for
  every target except JS, wasmJs and wasmWasi. The cryptography-kotlin jars have no module
  names, so its jar has no `module-info.class`, and Java takes the module name
  `archivekodec.crypto.jvm` from the file name. It shares no package with the core, so both
  jars load together on the Java module path.

- Added PPMd. `Codecs.PPMD` and `ArchiveKodec.ppmd` are var.I revision 1 in ZIP's
  method 98 framing, so ZIP PPMd entries now read; decoding supports the restart and
  cut-off restore methods. The 7z reader now decodes PPMd var.H folders. Both models
  are ported from the reference allocator, so memory exhaustion restarts or prunes at
  the same symbol as 7-Zip. New `ArchiveLimits.maxDecoderMemory` (default 256 MiB)
  caps the model memory a header can ask for.
- `LzOutput` now enforces output and ratio limits on single-byte writes below its
  first growth, which affected brotli literals and PPMd.

- Added brotli (RFC 7932): `Codecs.BROTLI` and `ArchiveKodec.brotli`. Decoding covers
  context modelling, block switching, metadata and uncompressed meta-blocks, and the
  static dictionary with all 121 transforms; the dictionary is embedded as raw DEFLATE
  and inflated on first use. The encoder writes valid streams without context
  modelling or dictionary references. Brotli has no magic bytes, so it is not sniffed.

- Added `ExtractionBudget`, an archive-wide output cap shared across reads:
  `reader.read(entry, budget = budget)` decodes under the bytes the budget has left
  and charges what it produced, so a loop over every entry cannot pass the total.

- GNU thin `ar` archives (`!<thin>`) are now sniffed and listed. Their members are
  read through the new `ExternalMemberResolver`, passed to `ArReader` or through
  `ArchiveOpenOptions.externalMembers`; without one, reading refuses clearly.

- Added Zstandard: `Codecs.ZSTD` and `ArchiveKodec.zstd`, on new FSE and Huff0 stages.
  Decoding covers raw, RLE and compressed blocks, every literal and sequence table
  mode with reuse across blocks, repeat offsets, skippable and concatenated frames,
  and verifies the xxHash64 content checksum; dictionary frames are refused. ZIP
  method 93 entries now read and `ArchiveKodec.decompress` detects zstd. The encoder
  writes valid frames with predefined tables, less tightly than `zstd -3`.

- Added `SevenZipReader`, also returned by `ArchiveKodec.open` for 7z archives. It
  decodes compressed headers and folders using copy, LZMA, LZMA2, Deflate,
  Deflate64, bzip2, delta and BCJ x86 coders, verifies folder and file CRCs, and
  caches the last decoded folder so a solid block is decoded once for sequential
  reads. AES, BCJ2, other branch filters and PPMd are refused by name. The xz
  decoder now also accepts the x86 BCJ filter.

- Added the LZMA family: `Codecs.LZMA` (`.lzma`), `Codecs.LZMA2` (raw chunks) and
  `Codecs.XZ`, with `ArchiveKodec.lzma`, `.lzma2` and `.xz`, on a shared range coder.
  xz decoding verifies CRC-32, CRC-64 and SHA-256 checks and the index, accepts the
  delta filter, multiple blocks and concatenated streams, and refuses BCJ filters by
  name. ZIP method 14 entries now read, and `ArchiveKodec.decompress` detects xz.
  The encoders write standard streams but compress less tightly than `xz -6`.

- Added bzip2: `Codecs.BZIP2` and `ArchiveKodec.bzip2` decode any block size,
  concatenated streams and randomised blocks with CRC verification, and encode at
  level 9. ZIP method 12 entries now read, and `ArchiveKodec.decompress` detects
  bzip2 streams. A `.tar.bz2` opens with `ArchiveKodec.open(ArchiveKodec.decompress(bytes))`.

- Added Deflate64 (PKWARE "enhanced deflate"): `Codecs.DEFLATE64`,
  `CodecId.DEFLATE64`, `ArchiveKodec.deflate64` and a default binding for ZIP
  method 9, so method-9 entries now read. Decoding supports the 64 KiB window and
  long matches; encoding emits DEFLATE-compatible codes that Deflate64 decoders
  accept. Unknown-method examples now use method 11.

- Entries now report `lastModifiedEpochSeconds` (UTC) from every reader, plus the
  new `unixMode` (Unix `st_mode` with type bits) and `comment` (ZIP entry comment).
  ZIP prefers the extended timestamp and reads DOS time as UTC; an empty TAR time
  is null rather than 0. `ZipWriter.FileSpec` gains `lastModifiedEpochSeconds`,
  `unixMode` and `comment`, and `ZipWriter.write(files, comment)` sets the archive
  comment. Specs without them still produce byte-identical archives. Entry and
  FileSpec equality include the new metadata.

- `TarReader` now applies pax extended headers: `x` records to the next member and
  `g` records to every later one, overriding `path`, `size` and `mtime`. Sparse
  members (GNU `S`, pax GNU sparse 0.0, 0.1 and 1.0) list their expanded size and
  read with zero-filled holes, instead of returning the compacted stored bytes.

- **Breaking:** built-in readers now run `PathGuard` while listing. With the
  default policy, `entries()` throws `ArchivePathException` for an empty,
  absolute, drive-letter, `..` traversal or control-character name; root
  directory entries such as `./` stay allowed and names keep their stored
  spelling. The new `ArchiveLimits.rejectUnsafeNames` (default true, false in
  `UNBOUNDED`) turns the check off for callers that apply their own policy.

- **Breaking:** `ArchiveEntry` construction is now fixed: a three-argument
  `(name, size, isDirectory)` constructor, `ArchiveEntry.Builder`, the
  `ArchiveEntry(name, size, isDirectory) { ... }` factory and `copy { ... }`.
  The field-list constructor, named-argument `copy` and `component1`–`component8`
  are removed, so future metadata can be added without breaking compiled callers.
  `toString()` now escapes and bounds the name. Migrate `entry.copy(name = x)` to
  `entry.copy { name = x }`.
- **Breaking:** implementing `Codec` or `ArchiveReader` in Kotlin now requires
  `@OptIn(ExperimentalArchiveImplementation::class)`, because members may be added
  to those interfaces. Calling them is unchanged. `RandomAccessSource` stays open.

- **Breaking:** `ArchiveEntry.dataOffset`, its constructor and `copy` parameter
  and `component9` are removed. Positions are private reader state. Built-in
  readers now only read entries they listed, or unchanged copies of them;
  hand-built entries, entries from another reader and changed copies throw
  `ArchiveFormatException` naming the entry before any payload read, instead of
  reading from an unchecked offset. Entry equality no longer includes a position.
  Built-in listings are read-only snapshots. Custom readers keep their own locators.

- ZIP entries expose their raw compression method through nullable `zipMethod`,
  preserved by copies without changing the existing entry constructor or copy
  signatures. Unknown methods now report `zip-method-N` codec identifiers instead
  of STORE. Custom codec bindings retain the original method number; encrypted
  entries remain marked and refused before payload decoding.

- **Breaking:** `ArchiveFormat` is now an open immutable identifier class. Recompile
  consumers, add fallback branches to dispatch, and replace enum enumeration/ordinal
  usage with registered descriptors.
  `id` is canonical lowercase ASCII; existing constants, uppercase `name` and
  diagnostic strings remain. Swift constants now use `ArchiveFormat.companion`.
- Added immutable `FormatRegistry` and `FormatSpec` registration, custom detection
  at arbitrary source offsets, and explicit format selection through `ArchiveKodec`.
  New descriptors run first; built-in probes share one header read. Reader factories
  receive immutable `ArchiveOpenOptions` for limits, names and codec bindings.
  Gzip opening retains one-layer decoding, the selected registry and source ownership.

- **Breaking:** `CodecId` is now an open immutable class, with canonical lowercase
  ASCII names and value equality. Existing constants and `displayName` remain;
  enum `entries`/`values`/`valueOf`/ordinals and the `implemented` flag are removed.
  Recompile consumers, add an `else` to identifier dispatch, and query registry
  availability instead. `name` and `toString()` now return the lowercase codec name.
- Added immutable `CodecRegistry.DEFAULT.with(codec, zipMethod)` registration and
  per-`ZipReader` injection. Same-id replacements update existing ZIP bindings;
  explicit method bindings support external codecs without changing global defaults.
  Custom decoding retains ZIP header, output-size, policy and CRC validation.

- Added `ArchiveKodec.open(bytes)`, gzip-wrapped container opening, detected stream
  decoding, codec lookups by name/format, and LZ4/Snappy accessors. Opening unwraps
  one gzip layer under the supplied policy, then retains that policy on the reader.
  Successful source opens transfer ownership through to reader close; failed opens
  leave the source with the caller. Automatic stream decoding supports gzip, zlib,
  LZ4 and framed Snappy; unsupported errors identify the detected format.

- Added Java static utility calls, constant fields, interface convenience overloads
  and default-argument overloads for builders, copies and codec helpers. A reader's
  `read(entry)` retains its configured limits. JVM helper classes are now
  `RandomAccessSources`, `ArchiveReaders` and `ArchiveKodecIo`. These static/field
  changes and class renames break JVM binary compatibility: recompile consumers
  and update Java imports/calls. Kotlin named arguments remain supported.

- Added immutable `GzipHeader` metadata with builders and owned extra-field
  snapshots, `Gzip.compress(data, header)` and first-member `Gzip.readHeader`.
  Names/comments use Latin-1; timestamp, OS, XFL, FTEXT, extra bytes and optional
  FHCRC are exposed. Header inspection validates framing and FHCRC without
  decoding payloads. Default compressed output remains byte-for-byte unchanged.

- Added an explicit `InitramfsReader` for complete uncompressed newc/crc buffers,
  exposing segment bounds and members, resetting hard links at trailers and
  reporting later malformed/unsupported segments with absolute offsets. Listings
  count entries globally and enforce the new `ArchiveLimits.maxSegments` ceiling,
  including empty segments. `CpioReader` retains single-archive behavior.

- Added `TarWriter` for regular files and directories, with ustar headers, prefix
  splitting, GNU long-name records, header checksums, block padding and two EOF
  blocks. Member descriptions own their payloads and expose stable builders; the
  output composes with the existing gzip codec for `.tar.gz`.

- Added `CpioWriter` for buffered newc and crc archives, with configurable Unix
  metadata, four-byte alignment, trailer records and owned member snapshots.
  Directories, symlinks, caller-described hard links and empty special records
  are supported; no odc, old binary or automatic filesystem extraction is added.

- Clarified that the default 10,000:1 compression-ratio ceiling cannot reject valid
  streams from the current codecs. Dense format-level fixtures cover defaults,
  custom ratio limits and per-call byte caps; default values remain unchanged.

- Added `ArWriter` for buffered GNU ar archives, with long-name tables, even-byte
  padding and configurable numeric metadata. Member descriptions own their payloads
  and use stable constructors/builders. Names are validated UTF-8 basenames; BSD,
  thin archives and linker symbol-index generation are outside this writer's scope.

- Decoders transfer exact-sized output buffers without a trimming copy. ZIP STORE
  reads return their owned payload buffer; DEFLATE and gzip use bounded size hints
  during growth. LZ4 blocks decode directly into the frame output, with growth
  capped by each frame's declared size and ratio budget. Limits, checksums and
  independent/linked block history remain enforced.

- DEFLATE decoding uses primary and secondary Huffman lookup tables, shared fixed
  tables and a wider bit buffer. Logical cursors preserve block/trailer boundaries;
  writes inside the checked output capacity avoid repeated ratio arithmetic.

- Added an unpublished JVM/Node benchmark module with fixed corpora, CPU-time
  sampling, JDK references, a documented baseline and a CI smoke comparison.

- DEFLATE and LZ4 use compact match tables for short inputs while retaining the
  original hash keys and match choices. Huffman symbol ordering now uses primitive
  arrays with the same frequency and symbol tie order, reducing temporary allocations.

- CRC-32, CRC-32C and CRC-64 now process eight bytes at a time using tables
  initialized once for each polynomial. Short tails and split updates retain
  their checksum values; CRC-64 keeps 32-bit arithmetic in its input loop.

- Adler-32 and CRC-64 no longer perform 64-bit arithmetic for each input byte.
  Adler-32 bounds signed 32-bit sums with shorter blocks; CRC-64 keeps its state
  and lookup tables in two 32-bit halves. Checksum values and streaming APIs are unchanged.

- DEFLATE, LZ4 and Snappy decoders now copy non-overlapping matches in bulk.
  Overlapping matches keep their forward-copy semantics, including matches
  spanning LZ4 frame history and the current block; LZ4 single-byte runs use a fill.

- Added explicit Snappy framed encoding and decoding through `SNAPPY_FRAMED`
  and `Snappy.frameCompress`/`frameDecompress`, with CRC-32C validation, chunk and
  combined output limits, concatenation and skippable chunks. The sniffer now
  recognizes the framed identifier; `SNAPPY` codec APIs continue to handle raw blocks.

- LZ4 encoding now increases its search step after repeated misses, compresses
  frame blocks directly from input slices, and extends matches four bytes at a
  time. Block independence and the required final literals are preserved.

- Snappy compression now finds repeated sequences and emits back-references,
  including all three offset encodings and split long matches. Its bounded hash
  table uses at most 64 KiB; raw-block APIs and decoding limits are unchanged.

- Public metadata, format and codec identifiers now have individual API descriptions.
  Reader, codec, wrapper and IO entry points document their current failure contracts,
  and Dokka reports undocumented public declarations. No API or runtime behavior changed.

- Binary readers and writers now share internal byte-order helpers, and zlib
  decoding and sniffing share header validation. The test fixtures share one hex
  decoder, with a registry check keeping codec support flags in sync. Removed
  unreachable ZIP64 member-size and offset branches from the buffered writer;
  entry-count ZIP64 end records remain supported. Public APIs are unchanged.

- CpioReader now rejects empty input and unknown or truncated header magic with
  `ArchiveFormatException`, including after valid records. Failed listings never
  expose or cache a partial result. The sniffer recognizes both byte orders of
  old binary cpio; listing that unsupported dialect throws
  `ArchiveUnsupportedException` naming the header offset. ASCII cpio trailers
  and their following block padding remain supported.

- ZIP, TAR, ar and cpio listings now enforce `ArchiveLimits.maxEntries` while
  parsing, with a default ceiling of 100,000 entries. ZIP checks both the declared
  count and actual directory records, including wrapped classic counts. Container
  metadata and end markers are excluded; directories and cpio hard-link records
  count as entries. Excess counts throw `DecompressionBombException` before an
  additional entry is retained, and failed listings are not cached. For larger
  trusted archives, pass a policy with a larger `maxEntries` to the new reader
  constructors or `ArchiveKodec.open` overloads. Existing overloads remain.
  `ArchiveReader.limits` exposes the reader policy and supplies the default for
  each `read`; an explicit read policy still overrides it. Output byte limits
  remain per call, with no archive-wide accumulation.

- Breaking binary change: `ArchiveKodec.VERSION` is a `@JvmStatic val` instead of a
  `const val`, so it reports the version of the jar that runs rather than one
  inlined at compile time. Kotlin source that reads it is unchanged, but it can no
  longer appear in constant expressions such as annotation arguments. Java callers
  use `ArchiveKodec.getVERSION()` instead of the removed static field. The value
  is copied from the publishing version in `library.module-template.yaml` by
  `./kotlin do updateVersion`, and `./kotlin check version` fails when the two differ.
  The portable CI lane runs that check, and fails when the README coordinates name
  another release.

- The JVM and Android classes are Java 8 bytecode (major version 52) instead of
  Java 21 (65), so they load on Java 8 through 20 as well. The JVM compilation uses
  `-Xjdk-release=8`. Both jars contain a `module-info.class` with the module names
  `io.github.yuroyami.archivekodec` and `io.github.yuroyami.archivekodec.io`. Each
  module exports all of its packages and requires its dependencies transitively.
  Language and API version are pinned to Kotlin 2.2, so consumers need Kotlin 2.1
  or newer. Building still needs JDK 21.

- Both artifacts now build for `wasmJs`, `wasmWasi`, `macosArm64`, `tvosArm64`,
  `tvosSimulatorArm64`, `watchosArm32`, `watchosArm64`, `watchosDeviceArm64`,
  `watchosSimulatorArm64`, `linuxX64`, `linuxArm64`, `mingwX64` and the four
  androidNative targets. `archivekodec-io` also gains `js`, so the two artifacts
  share one target matrix and can go in the same `commonMain`. That matrix covers
  every target KitePDF and ImageKodec declare. `macosX64` and `tvosX64` are not
  added, because Kotlin 2.4 deprecates them. No public API changes; the klib ABI
  references list the new targets.

- Breaking ZIP file model change for the next minor release: `ZipWriter.FileSpec`
  is an ordinary immutable class with fixed two/three-argument constructors, a
  builder action factory and `copy { ... }`. Use `ZipMethod.STORED` or `DEFLATED`
  instead of `CodecId`; the default remains deflated. The codec getter, generated
  field-list copy and component functions are removed. Payloads are snapshotted
  and the public data getter returns a copy. Equality/hash use content consistently,
  and descriptions show a bounded escaped name, byte count and method. Native
  construction/build/copy use a throwing argument-error bridge for future metadata
  validation. Existing encoded ZIP bytes and complete filename preflight are preserved.

- Breaking policy API change for the next minor release: `ArchiveLimits` is an
  ordinary immutable class with a private constructor. Use `ArchiveLimits { ... }`
  and `limits.copy { ... }` in Kotlin, or configure `ArchiveLimits.Builder` and call
  `build()` from Java/Swift. The field-list constructor, data-class copy and
  component functions are removed. Builder/factory/copy signatures remain fixed
  when settings are added. Every build takes an independent snapshot and rejects
  negative settings with a named `IllegalArgumentException`, exported through
  Swift throws. Default values and zero budgets keep their existing meaning.
  Deprecated gzip/zlib `maximumSize` overloads reject negative caps with the same
  catchable argument error.

- Breaking API changes for the next minor release: `ByteArrayBuilder`,
  `InflateError.fromPuff` and the raw `Lz4.blockCompress` / `blockDecompress`
  helpers are internal. Use a registered codec or the public LZ4 frame operations.
  `InflateError.SPACE_EXHAUSTED` is removed; output that cannot fit in a ByteArray
  throws the shared `ArchiveSizeException`. Rebuild callers and update code that
  referenced those helpers or the removed enum entry. Enum ordinals after that
  entry change; persist the documented error codes rather than ordinal positions.
  Direct `Deflate`, `Inflate`, `Gzip` and `Zlib` operations remain supported
  low-level public APIs. Both modules require strict explicit API declarations
  and committed ABI references for the JVM and for the klib platforms.

- DEFLATE dynamic trees use optimal length-limited package-merge coding with
  symbol-coverage, length and code-space checks. This fixes oversubscribed trees
  that made raw DEFLATE, gzip, zlib and deflated ZIP output undecodable for skewed
  inputs. Compressed bytes can change; decoded content and public APIs are unchanged.

- ZIP, TAR, ar and cpio readers own and close their supplied source exactly once,
  clear cached metadata on close, and reject subsequent listing or reads with
  `ArchiveClosedException`. Cleanup failures leave the reader closed. Kotlin
  `ArchiveReader.use` and an `asAutoCloseable()` view support scoped cleanup with
  suppressed secondary errors while preserving the Swift throwing contract.

- ZIP writing uses the valid reproducible default timestamp 1980-01-01 00:00:00
  in both headers. The DOS date field is 0x0021 instead of the invalid zero month
  and day; output remains independent of the clock and timezone.

- ZIP end records must have a comment length that reaches EOF. False candidates
  inside comments are skipped, and multi-disk metadata in classic/ZIP64 end
  records, locators, or entries throws `ArchiveUnsupportedException` with context.
  Every central-directory entry sentinel must resolve through a complete ZIP64
  extra field in the specified order. Missing, truncated, duplicate, or out-of-range
  required fields throw `ArchiveFormatException` with the entry name and metadata offset. Resolved
  32-bit maximum values remain valid metadata.

- ZIP listing parses the whole central directory and rejects mismatched counts,
  incomplete records, unexplained trailing bytes, and overlap with end records.
  Classic counts may wrap modulo 65536; ZIP64 counts must match exactly. The exact
  classic maximum count is supported without ZIP64. Optional directory signature
  records are bounds-checked, and a present ZIP64 locator supplies the authoritative
  fields even when the classic fields are not sentinels.

- ZIP writing rejects names longer than 65535 UTF-8 bytes before output assembly
  or compression, with `ArchiveFormatException` carrying the entry name. Names
  at the exact byte limit remain supported. Both local and central headers now
  declare UTF-8, preserving accented, CJK, and non-BMP names in other ZIP readers.

- LZ4 frames verify the full descriptor checksum and every advertised block and
  content checksum. Block integrity is checked before decoding or copying;
  checksum mismatches and truncated fields throw `ArchiveFormatException` at the
  checksum field. Content integrity is checked before allocating the final output
  copy, reducing allocation when corrupted content is rejected.

- Expected core and adapter failures export through NSError/Swift throws with
  `ArchiveException` as the shared contract. Reader/codec interfaces, direct
  engines, wrappers, guards, writers, and source helpers declare their throwing
  behavior. This changes the Objective-C selectors and Swift signatures of
  formerly non-throwing operations; Apple consumers must rebuild and use `try`.
  JVM method descriptors remain compatible, while Java source callers must handle
  the now-declared checked archive exceptions.
- Unsupported readers/writer codecs use `ArchiveUnsupportedException`. Remaining
  generic ZIP/ar parser failures use typed format errors. Entry reads retain their
  original cause and attach source offset/name context, including rebasing codec
  offsets into the archive. IO adapters wrap source IO failures in
  `ArchiveIOException` while preserving the original cause.
- The IO framework explicitly exports its core and kotlinx-io API dependencies,
  giving standalone Swift consumers usable public types.
  `integration-tests/swift-consumer/run.py` compiles and runs independent core/IO
  consumers and verifies NSError signatures.

- ZIP validates every non-null CRC-32, including zero. Mismatches report the
  entry name and payload offset through `ArchiveFormatException`.

- All implemented codecs enforce `maxCompressionRatio`, including stored and
  compressed LZ4 blocks under a cumulative frame policy. STORE and uncompressed
  TAR/ar/cpio payloads honor their 1:1 ratio before copying or reading data.
  Empty output remains valid under a zero ratio.

- DEFLATE, gzip and zlib enforce output and compression-ratio budgets before
  growing or copying output. Concatenated gzip members share one total budget
  while keeping separate DEFLATE history.
- gzip checks optional header CRC-16 and every member’s CRC-32/ISIZE. It decodes
  all members, accepts zero padding between/after members, and rejects other
  trailing data or damaged later members. The zlib fallback validates the same
  zlib integrity rules as direct decoding.
- zlib checks Adler-32 at the final DEFLATE block’s boundary and rejects bytes
  after its trailer. Raw whole-array DEFLATE also rejects trailing bytes.
- Direct `Inflate.inflate`, `Gzip.decompress` and `Zlib.decompress` accept
  `ArchiveLimits`; omitted policies use `ArchiveLimits.DEFAULT` (2 GiB output,
  10000:1 ratio). This raises the direct gzip/zlib default from 4 MiB to the shared
  default. Explicit byte budgets remain available through the policy.
- Existing gzip/zlib `maximumSize: Long` source calls remain available as deprecated
  delegates. Their JVM default-call bridges now use the static signatures described
  above and require recompilation. `Gzip.DEFAULT_MAXIMUM_SIZE` remains the old
  4 MiB value for explicit compatibility use, but is deprecated and no longer
  controls defaults. Zero-byte budgets accept empty output. Budget violations
  now consistently throw `DecompressionBombException`; malformed wrapper headers,
  trailers and checksum mismatches throw `ArchiveFormatException`.
- The JDK interop helper requires a completed stream and full input consumption,
  including the zlib trailer, and releases native inflater resources on failures.
