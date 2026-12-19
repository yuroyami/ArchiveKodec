# Stage 6: full symmetry

Issue #154, Stage 6. Done when `docs/formats.md` has no "No" in a write or encode column except
RAR, the differential lane reads every written format with its reference tool, and the Stage 3
size budgets still hold.

## Where it is

Writers exist for ZIP (STORE and DEFLATE, ZipCrypto and WinZip AES), TAR (ustar with GNU long
names, files and directories; the streaming writer adds a pax size above 8 GiB), cpio (newc, crc,
odc) and ar (GNU and BSD names). Each is a `public object XWriter` with an immutable `FileSpec`
and a `write(files): ByteArray`, plus a fail-stop `XStreamWriter(sink)` with `putFile`,
`putDirectory` and `finish`. There is no 7z, ISO, SquashFS, CAB or WIM writer, and no encoder
for LZX, XPRESS, LZNT1, BCJ2 or HUFF/CDIC.

Method binding from Stage 1 is decode-only: `MethodDecoder` objects registered with
`CodecRegistry.withMethod(format, method, ...)`. Writers call their codecs directly
(`ZipWriter` switches on STORED and DEFLATED), and the ZIP module depends on `flate` alone.

The entry metadata model the owner approved (entry types, nanosecond times, uid/gid and names,
devices, xattrs, Windows attributes) exists on `ArchiveEntry` for reading. Writers take their own
narrower `FileSpec`s: seconds, no names, no xattrs. Alternate data streams are not entries yet.

The differential lane reads back TAR, cpio newc, ZIP (stored and deflated) and GNU ar output.

## Design

### D1. Encoder method binding

`MethodEncoder` in `base`, the mirror of `MethodDecoder`: given the entry's data (or a sink, for
streaming), it writes the method's bytes and returns the method's properties (the 7z coder
properties, ZIP's LZMA header, the SquashFS compressor options). Modules register theirs as they
register decoders, `CodecRegistry.withMethodEncoder(format, method, encoder)`, and the umbrella
registry carries all of them. Writers look methods up in the registry they are given (by default
the umbrella's), so `archivekodec-zip` gains no dependency on lzma, bzip2, zstd or ppmd: a ZIP
app that writes DEFLATE only still carries none of them, and asking for a method whose module is
absent fails with the module's name.

### D2. One entry model for writers

`EntrySpec` in `archive-api`: the write side of `ArchiveEntry`, with its builder: name, type
(`EntryType`), data (a `ByteSource` with its size, or bytes), link target, mode, uid/gid and
owner/group names, the four `ArchiveTime`s, device numbers, xattrs, Windows attributes, and a
per-entry method and options where the format has them. Every new writer takes `EntrySpec`s; the
existing writers gain an overload that takes them, and keep `FileSpec` as it is. Each writer
documents what it drops (ZIP has no device numbers; ISO without Rock Ridge has no owners) and
`strict` writers reject what they would drop.

Alternate data streams become entries of their own (`file:stream`, type FILE, with a
`streamOf` link to the main entry) in the WIM reader and writer; reparse points stay later.

### D3. Seekable output

7z, ISO, CAB, WIM and SquashFS put tables before or after the data with offsets that point
across it. Their writers stream data to a `RandomAccessSink` (Stage 2's
`ByteArrayRandomAccessSink` in memory, `FileRandomAccessSink` in `archivekodec-io`) and patch
headers at `finish`, so memory stays near one entry's buffer plus the tables, never the archive.
A `ByteArray` convenience (`write(entries): ByteArray`) wraps the in-memory sink.

### D4. Determinism

Every writer's output is a function of its inputs and options: entries in the given order, no
clock reads (a missing time is written as the format's zero or omitted), no random salts unless
encryption asks for them (and then from the `CryptoProvider`). The reproducible-image rule of
SquashFS (`mksquashfs -reproducible`) holds for all: the same entries give the same bytes on
every platform, pinned by golden hashes as Stage 4's encoders are.

### D5. Proof by the reference tool

Each writer lands with its read-back in `DifferentialTest.archiversReadWhatEachWriterWrites`:
7z by `7z t` and `7z x`, ISO by `xorriso -osirrox` and `bsdtar`, SquashFS by `unsquashfs`, CAB by
`cabextract` and `gcab -x`, WIM by `wimlib-imagex apply`, ar by `ar t`/`nm --print-armap`, TAR by
GNU tar and bsdtar with `--xattrs`, and each ZIP method by `7z t` (unzip knows only some). The
known gaps a tool has (for example `unzip` and method 95) are marked `known`, as the reader cases
are.

### D6. Codecs that gain encoders become public codecs

LZX, XPRESS (Huffman), LZNT1 and LZO1X become `CodecId`s with decoder and encoder, in the module
whose formats use them (`cab-wim` for LZX, XPRESS and LZNT1; `fast` for LZO1X). Their encoders
follow the reference designs: wimlib's LZX and XPRESS compressors (near-optimal parsing at high
levels, lazy below), the NTFS LZNT1 chunk format, and LZO1X-1 and -999. Level semantics follow
wimlib's (compression level 1 to 100, default 50) and lzop's.

### D7. Crypto on write

7z AES-256 needs CBC encryption: `CryptoProvider.aesCbcEncrypt` and `ConstantTimeAes.encryptCbc`,
with the salt and IV from the provider's random source. Encrypted headers (`-mhe=on`) encrypt the
compressed header stream the same way.

### D8. The WIM writer

`WimWriter` in `archivekodec-cab-wim`, a `public object` like `CabWriter`: `writeEntries` for one
image and `writeImages` for several (`WimWriter.Image`: name, description, creation time and its
`EntrySpec`s), each to a `RandomAccessSink` or to a `ByteArray`. The layout is wimlib's: the
208-byte header, every blob (file data) in entry order, one metadata resource per image, the
resource table, then the XML data. Nothing else is written: no integrity table, no boot image.

- **Compression** is the WIM's (the header names one): `CodecId.STORE`, `XPRESS_HUFFMAN` or `LZX`
  (LZX by default, as `wimlib-imagex capture`), at wimlib's levels 1 to 100, in chunks of a power
  of two (32 KiB by default; XPRESS 2^12 to 2^16, LZX 2^15 to 2^21). A chunk that does not
  shrink is stored whole, as the format allows. An entry can ask for `STORE` alone, which writes
  its resource uncompressed. LZMS and solid resources are not written.
- **Streaming**: a blob is read a chunk at a time, hashed, compressed and written in place; its
  chunk table, whose size the blob's size fixes, is filled in as each chunk lands. Memory is one
  chunk and the encoder's window, plus each image's directory tree.
- **Deduplication**: blobs are keyed by SHA-1. Data given as bytes is hashed first and a
  duplicate is never written; a streamed duplicate is found once written, and the next blob
  overwrites it. The sink is truncated at the end when such a blob was the last thing written
  past the final size.
- **Tree**: names split on `/`; missing parent directories are added (attributes 0x10, no
  times). Duplicate paths are refused. Children are written in the order given. Each directory
  is a run of dentries ending in an 8-byte zero, root first, as wimlib lays them out.
- **Metadata kept**: the three NTFS times (100 ns), `windowsAttributes` (read-only, hidden,
  system, archive, temporary, not-indexed, offline; `NORMAL` alone when none), hard links (a
  shared hard-link group id and the target's streams), and alternate data streams: an entry named
  `file:stream` (or `dir:stream`) whose owner is in the same image. A file with named streams
  writes its unnamed stream as the first stream entry, as Windows and wimlib do.
- **Dropped**, and refused when strict: mode, owners and their names, the change time, xattrs,
  comments, and attribute bits the writer does not produce (reparse point, encrypted, device).
  Symbolic links are refused until reparse points are written; devices, FIFOs and sockets are
  refused. Without a clock (D4) a missing time is 0, and the GUID is derived from the metadata
  and XML hashes unless given.
- **Proof**: `wimlib-imagex verify` passes, `wimlib-imagex apply` extracts every image file for
  file, `wimlib-imagex dir --detailed` lists the streams and hard links, and `WimReader` reads it
  all back; the differential lane gains `wim` cases.

### D9. Writers for the formats Stage 7 added (addendum to step 13)

Stage 7 added XAR, LHA, RPM, DMG and HFS+ readers and the LZFSE and LZVN decoders after this plan
was written, so step 14's "no No outside RAR" needs their write side. Each writer lives in its
format's module as a `public object` taking `EntrySpec`s, follows D2 (what it drops, `strict`
refusing it), D3 (a `RandomAccessSink`, with a `ByteArray` wrapper), D4 (no clock, golden hashes)
and D5 (the reference tool reads it in the differential lane).

- **LZFSE and LZVN encoders** (`archivekodec-lzfse`): ported from Apple's `lzfse` 1.0
  (`lzfse_encode_base.c`, `lzfse_encode.c`, `lzvn_encode_base.c`, BSD-3-Clause, notice kept),
  which is what `lzfse -encode` runs: LZFSE blocks (`bvx2`, with the `bvxn` LZVN and `bvx-`
  stored fallbacks the reference picks by size) and raw LZVN. Target: the reference tool's bytes
  exactly, pinned by fixtures from `lzfse -encode`; `lzfse -decode` reads ours.
- **XAR writer** (`archivekodec-xar`): the heap and a TOC of the XML the reader parses, zlib
  compressed, with its SHA-1 (or SHA-256 or MD5) checksum; per file the data encoded as gzip
  (zlib, `application/x-gzip`), bzip2, xz, LZFSE or stored, with archived and extracted
  checksums; directories, symbolic and hard links, devices and FIFOs, mode, owners and names, the
  three times in ISO 8601, and extended attributes as `<ea>` entries. No signatures. Read back by
  bsdtar and 7-Zip (no `xar` tool is packaged for Linux). The TOC precedes the heap and gives
  every offset in it, so, unlike D3, the heap is built in memory and the archive goes to a
  `ByteSink` in one pass (libarchive's writer spends a temporary file on the same).
- **LHA writer** (`archivekodec-lha`): header level 2 by default (0 and 1 on request), methods
  `-lh0-`, `-lh5-`, `-lh6-` and `-lh7-` (LZSS with blocks of static Huffman codes, the dictionary
  8, 32 or 64 KiB), CRC-16 of the data and of the level 2 header, the Unix extension headers
  (mode, uid and gid, owner names, the modification time) and directories; symbolic links as
  `name|target`, as lha writes them. The encoder is written from the format notes and lhasa's
  decoder (ISC), since lhasa has none. Read back by lhasa's `lha t` and `lha x`, and bsdtar.
- **RPM writer** (`archivekodec-rpm`): the lead, the signature header (the header's SHA-256 and
  SHA-1, the payload's SHA-256, sizes; no signature), and the main header with the package's own
  fields (`RpmWriter.Package`: name, epoch, version, release, architecture, OS, summary,
  description, license, group, URL, and the requires, provides and conflicts it is given) and
  the file list (base names, directory names and indexes, sizes, modes, devices, times, SHA-256
  digests, link targets, users and groups, inodes, flags); the payload cpio newc compressed with
  gzip, xz or zstd, or stored. No scriptlets, triggers or signing. Read back by `rpm -qlvp`,
  `rpm -K --nosignature` and `rpm2cpio | cpio -idm`.
- **HFS+ writer** (`archivekodec-dmg`): the test-only volume writer of Stage 7 made public and
  complete: HFS+ or HFSX (case-sensitive), the volume header and its copy, the allocation file,
  the catalog B-tree with thread records, an empty extents overflow file, data forks, resource
  forks from `file:rsrc` entries, hard links through the private metadata folder, symbolic
  links, modes, owners and times, and inline extended attributes in the attributes B-tree.
  Checked by `fsck.hfsplus -n` and 7-Zip.
- **DMG writer** (`archivekodec-dmg`): UDIF around a volume, as `hdiutil create -format UDZO`
  writes it: the image's partition map (`GPT` with one Apple_HFS partition, or a bare volume),
  each partition's `blkx` table of chunks (zlib by default, bzip2, LZFSE, raw, and zero runs),
  the XML property list, and the `koly` trailer with the data fork and master CRC-32 checksums.
  `DmgWriter.writeVolume(entries)` builds an HFS+ volume and wraps it; `writeImage` wraps raw
  bytes. Read back by `dmg2img` and 7-Zip.

## Plan

1. **Encoder binding and ZIP methods** (M): D1; `ZipMethod` gains Deflate64 (9), bzip2 (12),
   LZMA (14, with ZIP's own header: version, properties size, properties, and the end-of-stream
   flag, bit 1, with an end marker written), zstd (93), xz (95) and PPMd (98); the buffered and
   streaming writers take them per entry with `CodecOptions`. Reading gains method 20 (the
   deprecated zstd number). Each method read back by `7z t`.
2. **Entry model and TAR complete** (M): D2's `EntrySpec`; TAR writes pax records (long names,
   long links, sizes above 8 GiB, nanosecond times, uid/gid above 7 octal digits, names, xattrs
   as `SCHILY.xattr`), symbolic and hard links, character and block devices, FIFOs, and sparse
   files as pax 1.0 (`GNU.sparse.major/minor`) from a hole map. GNU tar and bsdtar extract each.
3. **ar complete** (S): the GNU and BSD symbol indexes from an object's symbols (given by the
   caller, since parsing ELF is out of scope: `ArWriter.FileSpec.symbols`), and thin archives.
   `docs/formats.md` corrected (BSD names are written already).
4. **Filters on write** (S): the BCJ, branch and delta encoders (Stage 4 step 8 adds them for
   xz), and a BCJ2 encoder after the LZMA SDK's `Bcj2Enc.c` (four streams, its own range coder).
5. **7z writer** (XL), in sub-steps that each read back with `7z`:
   a. the container, Copy, LZMA and LZMA2, one folder per file, headers plain;
   b. solid folders (by size and count, as `-ms`), compressed headers (`-mhc`), empty files and
      directories, anti-items left out, times, attributes;
   c. PPMd (var.H), bzip2, Deflate and Deflate64 coders, Delta, the branch filters and BCJ2
      (with its four-in, one-out bind pairs);
   d. AES-256 (D7) for data and for headers.
6. **Public LZX, XPRESS, LZNT1 and LZO1X** (L): D6, each with its round trip against the
   reference (`wimlib` for LZX and XPRESS through WIM, `lzop` for LZO1X, LZNT1 against
   Windows-produced fixtures and the decoder).
7. **CAB writer** (L): folders of stored, MSZIP (DEFLATE in 32 KiB blocks with `CK`) and LZX,
   files across folders, cabinet sets split at a size with the continuation flags.
   `cabextract` and `gcab` read each.
8. **WIM writer** (L): resources compressed with XPRESS or LZX in chunks, SHA-1 deduplication,
   several images, the XML data, the lookup table, alternate data streams (D2); `wimlib-imagex`
   applies and verifies each.
9. **ISO 9660 writer** (L): ISO level 1 to 3 names, multi-extent files over 4 GiB, Joliet,
   Rock Ridge (POSIX attributes, names, symbolic links, devices, times), El Torito with a
   no-emulation boot image; `xorriso` and `bsdtar` read each and `isoinfo -d` checks the tables.
10. **SquashFS writer** (L): every compressor it reads (gzip, LZMA, LZO, xz, LZ4, zstd) with
    their compressor options, fragments, duplicate detection, the id, export and xattr tables,
    devices, FIFOs and links, and reproducible output (D4). `unsquashfs` extracts each and
    `unsquashfs -stat` shows the options.
11. **HUFF/CDIC encoder** (M): a phrase dictionary built across the records of a book (the
    shared CDIC tables), the Huffman table of `HUFF`, records encoded against them; read back by
    our decoder and by Calibre's (in the differential lane when present).
12. **Folder to archive and ZIP in place** (M): in `archivekodec-io`, `archive(folder, into, format,
    options)` the mirror of `extract`, with the same link and path rules; ZIP append (new
    entries after the last one and a new central directory) and delete (the central
    directory rewritten without the entry, data left or compacted on request), both without
    rewriting the other entries.
13. **The formats Stage 7 added** (D9), each with its read-back, in this order since XAR and
    DMG use LZFSE: a. LZFSE and LZVN encoders (M); b. XAR writer (M); c. LHA writer with the
    `-lh5-` to `-lh7-` encoders (M); d. RPM writer (M); e. HFS+ writer (L); f. DMG writer (M).
14. **Close**: `docs/formats.md` with no "No" outside RAR, the differential lane covering every
    writer, and the size budgets checked: the plain-zlib and basic-ZIP profiles are unchanged,
    since new writers live in their format modules and methods are bound through D1.

## Progress

- Steps 1 to 4 are done (`8ad5f61`). D1's `MethodEncoder` and `CodecRegistry.withMethodEncoder`;
  ZIP writes methods 9, 12, 14 (with ZIP's LZMA header and the end marker), 93, 95 and 98, which
  7-Zip reads, and reads method 20 as zstd; D2's `EntrySpec` and `ArchiveWriteOptions` in
  `archive-api`, taken by `ZipWriter`, `TarWriter`, `ArWriter` and `CpioWriter`
  (`writeEntries`) and by `ZipStreamWriter` and `TarStreamWriter` (`put`); TAR writes all of pax
  (GNU tar 1.35 and bsdtar 3.7.2 extract it); ar writes GNU and BSD symbol indexes and thin
  archives; the BCJ2 encoder gives the LZMA SDK's bytes. `ZipMethod` gained entries, so an
  exhaustive `when` over it in a consumer no longer compiles: a source-compatibility note for
  the changelog of the release.
- Step 5 is done (`7c6a9db`): `SevenZipWriter`, `SevenZipStreamWriter`, `SevenZipWriteOptions`
  and `SevenZipCoder`. Copy, LZMA, LZMA2, PPMd, bzip2, Deflate, Deflate64, up to three delta and
  branch filters or BCJ2, solid folders by size and count, compressed headers, AES-256 for data
  and headers (`CryptoProvider.aesCbcEncrypt`, a default member). 7-Zip 23.01 tests and extracts
  40 option combinations file for file (RISC-V needs 7-Zip 24); sizes are within 0.1% of `7z a`
  but Deflate (+1.9%) and BCJ2 (+0.7%). Left: a BCJ2 folder is held in memory (under 2 GiB),
  streamed LZMA2 resets its dictionary every dictionary-size block, no multi-volume writing.
- Step 9 is done (`7c6a9db`): `IsoWriter`, levels 1 to 3, Rock Ridge 1.10, Joliet, multi-extent
  files over 4 GiB, one El Torito no-emulation entry with an optional boot information table,
  zisofs version 1, deterministic. xorriso 1.5.6, bsdtar and 7-Zip extract what `IsoReader`
  reads; `isovfy` finds no errors. Left: RR_MOVED relocation past 8 levels, PX inode numbers
  (RRIP 1.12), more than one boot entry, zisofs version 2, device numbers of 256 or more read
  by libarchive and xorriso as one number.
- Step 10 is done (`7c6a9db`): `SquashfsWriter`, every compressor the reader reads with
  mksquashfs's compressor options, fragments, holes, duplicates stored once, links, devices,
  owners, xattrs, directory indexes and the export table, reproducible: `unsquashfs -lln`
  matches `mksquashfs -reproducible` of the same tree, and the Linux 6.18 kernel mounts every
  compressor it supports. `SquashfsReader` now lists xattrs. Left: LZO is written as lzo1x_1
  only (lzo1x_999 now exists in `archivekodec-fast` and could be offered), xattr values are
  never written out of line, the extended inode's `sparse` field is 0.
- Steps 6 and 7 are done (`ee748f9`): LZX, XPRESS Huffman, LZNT1 and raw LZO1X are public codecs
  with encoders (`CodecId`, `Codecs`, `CabWimCodecs`; lzop at its levels 1 to 9). wimlib 1.14.4
  decompresses our LZX and XPRESS chunks (checked in an offline C harness, not in the repo);
  our LZX is 2 to 4% larger than wimlib's. `CabWriter` writes stored, MSZIP and LZX folders and
  cabinet sets; cabextract 1.11, gcab (single cabinets) and bsdtar read them. Left: Quantum and
  reserve areas on write; LZNT1 has no Windows-made fixture beyond MS-XCA's example.
- Step 11 is done (`ee748f9`): `HuffCdic.encode` and `HuffCdicOptions`; Calibre 7.6's MOBI
  reader decodes the output (`HuffCdicCalibreInteropTest`). The English Canterbury texts as one
  book take 35.6% against PalmDOC's 57.0%. Left: no MOBI writer uses it; the HUFF record's
  little-endian table copies and the CDIC `bits` choice are unverified against a Kindlegen file.
- Step 12 is done: `ZipEditor.append` and `delete` (data left or compacted), checked with
  `unzip -t`, `zipinfo` and `7z t` on archives from `java.util.zip`, Info-ZIP and 7-Zip;
  `RandomAccessSink.truncate`; `FileRandomAccessSink` on every target with a file system; and
  `archive`/`folderEntries` in `archivekodec-io` for ZIP, TAR (whole-compressed or not), cpio,
  7z, ISO 9660 and SquashFS. Left: the `io archive-folder` compliance row (the matrix scans the
  umbrella's tests only, and the umbrella cannot test-depend on `io`); compaction keeps space
  before the first member; found on the way, not fixed: `ZipReader` refuses Info-ZIP's piped
  `zip -fz -` archives (end record offset 0xFFFFFFFF without a ZIP64 locator). Decided on
  2026-12-19 (#167): kept refused, as every other reader does, and documented in docs/formats.md.
- Step 8 is done (D8): `WimWriter.writeEntries` and `writeImages`, uncompressed, XPRESS and LZX
  in chunks of 2^12 to 2^21 bytes, data stored once per SHA-1 across images (given bytes hashed
  first; a streamed duplicate overwritten, and the sink truncated when it was last), alternate
  data streams from `file:stream` entries, hard links as one inode, NTFS times and Windows
  attributes, the image names and descriptions in the XML data. wimlib-imagex 1.14.4 verifies
  and applies every compression and chunk size with no warning but the absent integrity table
  (and, on Linux, the named streams it cannot apply); `dir --detailed` lists the streams and the
  applied hard link is one inode; 7-Zip 23.01 extracts each in the differential lane. Sizes on
  the interop tree: LZX 142,824 bytes against wimlib's 138,298 (+3.3%), XPRESS 163,371 against
  163,323. `archive(folder, ...)` in `archivekodec-io` writes WIM and CAB too. Found on the way
  and fixed: `WimReader` named XPRESS entries' codec `CodecId("xpress")`, not
  `CodecId.XPRESS_HUFFMAN`. Left: reparse points (symbolic links and junctions) as raw bytes, per
  the metadata decision; integrity tables (`--check`); LZMS and solid resources (no LZMS
  encoder); split WIMs on write; security descriptors.
- Step 13a is done: `Lzfse.compress` and `compressLzvn`, ported from lzfse 1.0's encoder, and
  `LzfseCodecs.LZFSE` and `LZVN` as `Codec`s. The output equals `lzfse -encode`'s byte for byte
  on every Canterbury file, noise, runs, a 3 MB multi-block mix and inputs at the 8-byte and
  4 KiB boundaries (`LzfseInteropTest`), and the four fixtures of `LzfseTest`, which the tool
  wrote, come out of the encoder unchanged. The tool sizes its output buffer to the input and
  doubles it until the encoder fits, so its bytes are those of an unbounded buffer, which is what
  the port writes.
- Step 13b is done: `XarWriter.writeEntries`, to a `ByteArray` or a `ByteSink`. The markup follows
  what libarchive's own writer emits (checked side by side): `<type link="original">hardlink`
  for the first of a hard-link set and `link="id"` for the rest, `<device><major>`/`<minor>`,
  `<link type="broken">`, empty files without `<data>`. SHA-256 is header algorithm 3 in the
  28-byte header, as current xar numbers it; 7-Zip refuses xar 1.6's longer header with the name.
  bsdtar 3.7.2 lists and extracts stored, zlib, bzip2 and xz archives with SHA-1 or MD5 (it reads
  no LZFSE and no SHA-256 table checksum, nor `<device>` numbers, even its own); 7-Zip 23.01
  tests and extracts stored, gzip and bzip2 archives with every checksum, but refuses any entry
  that is not a file or directory and does not decode XML entities in names, whoever wrote the
  archive. LZFSE members are read back by `XarReader` alone.
- Step 13c is done: `LhaWriter.writeEntries`, to a `ByteArray` or a `ByteSink`. The encoder
  (`LhaEncoder`) is new: hash chains over the window with one step of lazy matching, blocks of
  16384 symbols, code lengths from the package-merge builder limited to 15 bits, canonical codes
  in the order Lhasa's tree builder assigns them, and the single-symbol form for a code with one
  symbol; at `-lh7-` its output is a little smaller than `gzip -9`'s on the docs' text and on
  an x86 binary (`-lh5-`'s 8 KiB window costs about 8% on the text). A member the method does not shrink
  is stored, as `lha` does. Level 2 headers carry the common header's CRC-16 and pad a length
  whose low byte is zero; symbolic links are `name|target` split at the last `/`, as LHa for
  UNIX splits them. Lhasa 0.4.0 (`lha t`, `lha x`) and bsdtar 3.7.2 test and extract every method
  at every level, and 7-Zip 23.01 extracts them in the differential lane. A full klib build for
  the ABI dumps found that `truncateAt` (step 12) lacked its `ExperimentalForeignApi` opt-in on
  Apple and Linux; fixed.
- Step 13d is done: `RpmWriter.writeEntries(package, entries)`, to a `ByteArray` or a `ByteSink`.
  The layout copies what rpmbuild 4.18.2 writes, dumped tag by tag: region tags 62 and 63 with
  their trailers, the `C` i18n table, `SOURCERPM` (which marks a binary package), the self
  provide and the `rpmlib()` requirements, `FILEVERIFYFLAGS` and `FILELANGS`, `PAYLOADDIGEST` and
  `PAYLOADDIGESTALT`, no compressor tag and empty flags for an uncompressed payload, and newc
  entries with `./` names, owners 0 and a hard-link set's data on its last member. rpm 4.18.2
  reports every digest OK and lists and extracts each compression; the differential lane adds
  `rpm2cpio | cpio` and bsdtar cases.
- Step 13e is done: `HfsWriter.writeEntries`, to a `ByteArray` or a `ByteSink`, written anew
  rather than by promoting the test-only writer, which stays as the readers' fixture builder
  (it makes fragmented forks and `decmpfs` files the public writer does not). Every size is known
  before the first byte, so the volume streams: the allocation file and the three B-trees (of
  any depth, nodes of 4 KiB or one block up to 32 KiB, padded to whole blocks), then each fork
  as one extent in entry order. Names are decomposed with Unicode 3.2's table, as macOS 10.3
  and later store them. HFS+'s case-insensitive order uses Kotlin's `lowercaseChar` with
  TN1150's ignorable characters, corrected by testing with `fsck.hfsplus -n` (Apple's
  `fsck_hfs` 540.1) as an oracle rather than by reading Apple's table (APSL): for every BMP
  character, a pair of names whose order differs when folded and when not, in both
  orientations, plus one folder of every unfolded character in order. 519 characters with a
  lowercase form today are not folded by HFS+ (Latin Extended-B and -C to -E, Coptic,
  Glagolitic, Cherokee and others added after its table), and Georgian capitals fold to
  Mkhedruli (U+10D0), not to Nuskhuri as Unicode now says; `HfsWriterInteropTest` keeps the
  one-folder check. A hard-link file's creation date must be the private folder's (`fsck_hfs` checks it).
  `fsck.hfsplus -n -f` accepts every option at block sizes of 512 bytes to 64 KiB and a
  20 000-file catalog of three levels; 7-Zip extracts the files (but for hard links, which it
  leaves empty) in the interop test and the differential lane.
- Step 13f is done: `DmgWriter.writeVolume(entries)` and `writeImage(bytes)`, to a `ByteArray`
  or a `ByteSink`, streaming one chunk at a time through the HFS+ writer's sink. The GPT layout
  is the protective MBR, the primary GPT header and table, free sectors to 40, the volume, and
  the backup table and header, each a `blkx` partition named as `hdiutil` names them; GUIDs and
  the `koly` segment ID are derived from the content. Chunks are zlib, bzip2, LZFSE or raw, zero
  fill for zeros (and `ignore` for the free sectors). LZMA (`ULMO`) was dropped from the plan's
  list in effect: no reference describes its stream, 7-Zip 23.01 refuses chunk type 0x80000008
  and `dmg2img` 1.6.7 skips it silently, so nothing could check it. `dmg2img` converts zlib,
  bzip2 and raw images to disks whose GPT 7-Zip lists and whose volume `fsck.hfsplus` accepts
  (the packaged `dmg2img` skips LZFSE chunks as it does `lzfse`-made ones); 7-Zip extracts the
  files of every compression, in the interop test and the differential lane. No `hdiutil` was
  available, so the layout follows the format notes, not a macOS-made image.
- Step 14, close: done; Stage 6 is closed.
  - `docs/formats.md` has no "No" outside RAR: LZVN's encode cell, the last one, now names
    `Lzfse.compressLzvn`.
  - The differential lane covers every writer: `DifferentialTest` has tar, cpio, ZIP, ar, 7z,
    ISO 9660, CAB, WIM, SquashFS, XAR, LHA, RPM, HFS+/HFSX and DMG cases, each read by the
    reference tools. The CI differential job now also runs every `*WriterInteropTest`, and
    installs `cabextract` and `genisoimage` for the CAB and ISO ones. All 25 pass locally on
    Ubuntu 24.04.
  - Size budgets: the class-loading checks pass. The zlib probe loads only `archivekodec-base`
    and `archivekodec-flate`, and the basic-ZIP probe only `archivekodec-zip`'s closure. zlib is
    unchanged on every platform measured.
  - zip and basic-zip grew by 3 KB in JS gzip, 9.8 KB in wasm and 28 KB native over the Stage 4
    and 7 baseline. The cause is Stage 7's split-ZIP reading (`ConcatenatedSource`); no writer
    is reached, as the bundles show. The new writers live in their modules, as D1 planned.
  - The baseline was recorded again for JS, wasmJs and linuxX64 (`size-probes/README.md`). The
    JVM row needs the Android SDK, which this environment has no licence acceptance for, so the
    size-probe job's first run records it: copy the JVM sizes from its `sizes.json` artifact
    into `baseline.json`.
