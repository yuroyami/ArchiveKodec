# Format support

The tables below say how much of each format ArchiveKodec implements. The
[compliance matrix](compliance.md) says which features a test checks, feature by feature.

## Codecs

| Codec | Decode | Encode |
| --- | --- | --- |
| STORE | Yes | Yes |
| DEFLATE (RFC 1951) | Yes, with an optional preset dictionary | zlib's levels 0 to 9, libdeflate's 10 to 12, and strategies, 9 to 15 window bits, preset dictionaries |
| Deflate64 (ZIP method 9) | Yes (64 KiB window, long matches) | Yes (64 KiB window, long matches) |
| zlib (RFC 1950) | Yes, with FDICT when you pass the dictionary | Yes, with FDICT |
| gzip (RFC 1952) | All members, with header and trailer checks | Yes |
| bzip2 | Any level, concatenated streams, randomized blocks, CRC checks | Levels 1 to 9 (`Bzip2Options`) |
| LZMA (`.lzma`) | Known size or end marker | Greedy and lazy parser, no end marker |
| LZMA2 (raw chunks) | Yes | LZMA chunks, stored when incompressible |
| xz | CRC-32, CRC-64 and SHA-256 checks, delta and branch filters (x86, PowerPC, IA-64, ARM, ARM-Thumb, SPARC, ARM64, RISC-V), the index, concatenated streams | LZMA2 with CRC-64, in one block or blocks of a given size, after up to three delta and branch filters (all those it reads) |
| Unix compress (`.Z`) | LZW with 10- to 16-bit codes; 9-bit streams are refused | 16-bit codes, block mode |
| lzop (`.lzo`) | LZO1X blocks, Adler-32 and CRC-32 checks; filters and multi-part files are refused | lzop's levels 1 to 9 (LZO1X-1(15) at 1, LZO1X-1 at 2 to 6, LZO1X-999 at 7 to 9; level 5 by default), 256 KiB blocks, Adler-32 |
| LZO1X (raw block) | Yes | lzop's levels 1 to 9, as above (level 3 by default) |
| lzip (`.lz`, version 1) | Concatenated members, CRC-32 and size trailers | One member with an end marker |
| zstd (RFC 8878) | All block, literal and table modes, skippable and concatenated frames, xxHash64 checks, dictionaries (formatted or raw content, `ZstdCodecs.decoder`) | Levels -7 to 22 after zstd 1.5.5 (Huffman literals, FSE tables, every parser), long-distance matching, dictionaries and dictionary training |
| brotli (RFC 7932) | Context modeling, block switching, the static dictionary with all 121 transforms; large-window streams (`brotli --large_window`, windows up to 1 GiB) with `BrotliCodecs.decoder(largeWindow = true)` | One prefix code for each category, no dictionary references; large-window streams with `BrotliOptions.largeWindow` |
| PPMd var.I rev. 1 (ZIP method 98) | Restart, cut-off and freeze restore | 7-Zip's levels 1 to 9 (order 4 to 12, 1 to 256 MiB; level 5 by default), restart, cut-off and freeze restore |
| LZ4 (frame and block) | Yes, also legacy frames and dictionaries (`FastCodecs.decoder`) | 64 KiB to 4 MiB blocks, block and content checksums, content size, linked blocks, dictionaries with or without an ID |
| Snappy (raw block) | Yes | Greedy matching |
| Snappy (framed `.sz`) | CRC-32C checks | Yes, with stored chunks when incompressible |
| LZX (CAB and WIM) | Window sizes 2^15 to 2^21, E8 translation, verbatim, aligned and uncompressed blocks; WIM chunks (`CabWimCodecs.LZX`) and CAB folder streams (`CabWimCodecs.decoder`) | wimlib's levels 1 to 100 (50 by default) with `LzxOptions` (window, E8 translation); read by wimlib and cabextract |
| XPRESS Huffman (MS-XCA) | Yes, in 64 KiB blocks | wimlib's levels 1 to 100 (50 by default); read by wimlib |
| LZNT1 (MS-XCA) | Compressed and stored chunks | Lazy hash-chain matching in 4 KiB chunks, stored when incompressible |
| LZW (PDF, TIFF, GIF) | 9- to 12-bit codes in either bit order, early change or not, 2- to 8-bit literals | Yes, in every form it decodes |
| PackBits (TIFF, PDF `RunLengthDecode`) | Yes | Yes |
| PalmDOC (PalmDOC and MOBI text) | Yes | Hash-chain matching over the 2047-byte window |
| HUFF/CDIC (MOBI text) | Yes, with phrases decoded once and kept | A phrase dictionary shared by the book's records (suffix-array phrase search, optimal parse, codes up to 32 bits), phrases stored compressed where smaller (`HuffCdic.encode`) |
| LZFSE (Apple, `lzfse`) | Raw, LZVN and LZFSE (v1 and v2) blocks, concatenated streams; whole or streamed (`Lzfse`, `LzfseCodecs.LZFSE`) | The bytes `lzfse -encode` writes (raw, LZVN and LZFSE v2 blocks, chosen by size as the tool chooses); raw LZVN streams (`Lzfse.compressLzvn`, `LzfseCodecs.LZVN`) |
| LZVN (raw) | Yes, whole or streamed (`Lzfse.decompressLzvn`, `LzfseCodecs.LZVN`) | As the reference's `lzvn_encode_buffer`, with the end-of-stream opcode (`Lzfse.compressLzvn`, `LzfseCodecs.LZVN`) |

Large-window brotli streams are not RFC 7932: `Codecs.BROTLI` refuses them; read them with
`BrotliCodecs.decoder(largeWindow = true)`.

## Archives

| Format | Read | Write |
| --- | --- | --- |
| ZIP and ZIP64 | STORE, DEFLATE, Deflate64, bzip2, LZMA, zstd, xz and PPMd; the legacy Shrink, Reduce (factors 1 to 4) and Implode (4 or 8 KiB window, two or three trees); zstd as method 20 (deprecated) or 93; split archives (`zip -s`: `.z01` ... `.zip`, opened on `.zip`) and byte splits (`.zip.001`, ...) through `ArchiveOpenOptions.volumes` | STORE, DEFLATE and Deflate64; bzip2, LZMA (with the end marker), zstd (93), xz and PPMd through the writer's codec registry; entries appended and deleted in place (`ZipEditor`, deleted data left or compacted) |
| TAR (v7, ustar, GNU, pax) | Yes | ustar; from `EntrySpec`, pax records for long names and links, sizes past 8 GiB, nanosecond times, large ids, owner names and `SCHILY.xattr`, symbolic and hard links, devices, FIFOs and pax GNU sparse 1.0 files |
| 7z | Copy, LZMA, LZMA2, PPMd, Deflate, Deflate64, bzip2, 7-Zip-zstd's zstd, delta, the branch filters and BCJ2, compressed headers, solid folders decoded once; multi-volume archives (`.7z.001`, ...) through `ArchiveOpenOptions.volumes` | Copy, LZMA and LZMA2; PPMd, bzip2, Deflate, Deflate64 and 7-Zip-zstd's zstd through the writer's codec registry; delta and the branch filters (up to three) and BCJ2; solid folders by size and file count (`-ms`), compressed headers (`-mhc`), AES-256 data and header encryption (`-mhe`); empty files and directories, symbolic links, times and attributes, from `EntrySpec` |
| ar (GNU, BSD, COFF, GNU thin) | Yes, thin members through an `ExternalMemberResolver` | GNU and BSD, with a symbol index from the symbols you give; GNU thin |
| cpio (newc, crc, odc, old binary) | Yes | newc, crc and odc; from `EntrySpec`, links, devices and FIFOs with inodes and link counts assigned |
| ISO 9660 (Joliet, Rock Ridge, zisofs) and UDF 1.02 to 2.60 | Multi-extent and interleaved files; zisofs versions 1 and 2 decompressed; UDF file entries and extended file entries, short, long and extended allocation descriptors, embedded data, physical, sparable, VAT and metadata partitions; bridge images list Rock Ridge, else UDF, else Joliet (`IsoReader.iso9660(...)` lists ISO 9660); symbolic links read as their target | `IsoWriter`: ISO 9660 levels 1 to 3 (names mapped, made unique and sorted), Rock Ridge 1.10 (long names, modes, ids, times, symbolic and hard links, devices, FIFOs and sockets), Joliet, files of 4 GiB or more in several extents (level 3), an El Torito no-emulation boot entry with an optional boot information table, zisofs version 1 |
| CAB | Stored, MSZIP, Quantum and LZX folders, each decoded once; cabinet sets (files and folders that span cabinets, data blocks split between them) through `ArchiveOpenOptions.volumes`, from any cabinet of the set | Stored, MSZIP (levels 0 to 9) and LZX (any window) folders, files grouped into folders by method and size; cabinet sets split at a size, one sink per cabinet (`CabWriter.writeSet`), with files and data blocks continued across cabinets |
| WIM | Uncompressed, XPRESS, LZX and LZMS, solid resources (`.esd`, `wimlib-imagex --solid`), deduplicated resources with SHA-1 checks, several images as `1/`, `2/`, alternate data streams as `file:stream` entries; symbolic links and junctions as links with their targets; split WIMs (`name.swm`, `name2.swm`, ..., opened on the first part) through `ArchiveOpenOptions.volumes` | `WimWriter`: one or more images, uncompressed or XPRESS and LZX chunks of 4 KiB to 2 MiB at levels 1 to 100, data stored once per SHA-1 (across images too), alternate data streams from `file:stream` entries, hard links, NTFS times and Windows attributes, the image names and descriptions in the XML data; streamed to a sink a chunk at a time |
| SquashFS 4.0 | gzip, LZMA, LZO, xz with any branch filter, LZ4 and zstd, fragments, sparse blocks, symbolic links read as their target, devices and FIFOs listed; extended attributes | From `EntrySpec`: gzip, LZMA, LZO, xz (with branch filters), LZ4 (and HC) and zstd with their compressor options, 4 KiB to 1 MiB blocks, fragments, holes, duplicate files stored once, hard and symbolic links, devices, FIFOs, sockets, owners, `user.`, `trusted.` and `security.` extended attributes, directory indexes and the export table; the same entries give the same bytes |
| XAR (`.xar`, `.pkg`) | Stored, gzip (zlib), bzip2, xz, LZMA and LZFSE members; SHA-1, SHA-224, SHA-256, SHA-384, SHA-512 and MD5 table of contents and member checksums; symbolic and hard links, devices and FIFOs listed; extended attributes | `XarWriter`: stored, zlib (`application/x-gzip`, the default), bzip2, xz and LZFSE members; SHA-1, SHA-256, SHA-512 or MD5 checksums; directories, symbolic and hard links, devices, FIFOs and sockets, modes, owners, three times and extended attributes |
| LHA/LZH (`.lzh`, `.lha`, LArc `.lzs`) | `-lh0-`, `-lh1-`, `-lh2-`, `-lh4-` to `-lh7-`, `-lhx-`, `-lk7-`, `-lzs-`, `-lz4-`, `-lz5-`, PMarc's `-pm0-`, `-pm1-` and `-pm2-`; header levels 0 to 3; UNLHA32 UTF-16 names; self-extracting archives; directories and symbolic links; CRC-16 checks | `LhaWriter`: `-lh5-` (the default), `-lh6-`, `-lh7-` and `-lh0-`, stored when a method does not shrink a member; header levels 2 (the default), 1 and 0; directories and symbolic links, modes, owners and their names, modification times; CRC-16 checks |
| RPM (`.rpm`, `.src.rpm`) | Package formats 3 and 4: the file list from the main header (compressed or old file names, 64-bit sizes), with the header's SHA-256 or SHA-1 checked; cpio payloads (newc, crc and rpm 4.12's stripped `07070X`) compressed with gzip, bzip2, xz, LZMA or zstd, or stored; MD5, SHA-1 and SHA-2 (SHA-224 to SHA-512) file digests; symbolic and hard links, devices listed; `readEach` reads in one decode | `RpmWriter`: binary packages as rpmbuild 4.18 lays them out, from a `Package` (name, epoch, version, release, architecture, summary, description, license, group, URL, requires, provides, conflicts) and entries: newc payloads compressed with gzip (the default), bzip2, xz or zstd, or stored; SHA-256 file digests; the header's SHA-256 and SHA-1, the payload's SHA-256 and the MD5 in the signature header; directories, symbolic and hard links, devices, FIFOs, modes, owner names and times |
| DMG (UDIF `.dmg`) | Zero, raw, ADC, zlib, bzip2, LZFSE and LZMA (xz) chunks, decoded one at a time; the files of the largest HFS+ or HFSX partition, else every partition as a raw image (`0.name.ext`) with its CRC-32 checked | `DmgWriter`: an `HfsWriter` volume in a GUID partition table (the default) or alone, or raw bytes as one partition; zlib (`UDZO`, the default), bzip2 (`UDBZ`), LZFSE (`ULFO`) or uncompressed chunks, zero fill for zeros; partition and data fork CRC-32s |
| HFS+ and HFSX volume images | Plain or in an HFS wrapper, any block size; the catalog and extents overflow files; data forks, resource forks as `file:rsrc` entries, hard and symbolic links, inline extended attributes, owners, modes and dates; `decmpfs` files compressed with zlib, LZVN or LZFSE, inline or in the resource fork | `HfsWriter`: HFS+ (the default) or HFSX volumes from `EntrySpec`, 512-byte to 64 KiB blocks, sized to fit or to a given size; names decomposed and ordered as macOS orders them; folders, files and resource forks (`file:rsrc` entries), hard links through the private folder's `iNode` files, symbolic links, devices, FIFOs and sockets; modes, owners, the four dates and inline extended attributes |
| RAR4 and RAR5 | Stored members of both; RAR 1.5 and 2.0 compressed members, with RAR 2.0's multimedia (audio) compression; RAR 2.9 compressed members (RAR 3.x and 4.x: LZ77, PPMd and filters, including RAR's virtual machine); RAR5 compressed members (all methods, delta, x86 and ARM filters); solid archives; RAR 3.x AES-128 and RAR5 AES-256 encryption of members and of headers (`-hp`), with RAR5's password check; volume sets (`name.part1.rar`, ... or `name.rar`, `name.r00`, ...), members split across volumes read through `ArchiveOpenOptions.volumes`; CRC-32 and RAR5 BLAKE2sp checks | No |

The formats and features below are out of scope for 1.0. To ask for one, open an issue.

Refused on read:

- ZIP: PKWARE strong encryption, compressed patched data (bit 5) and masked local headers
  (bit 13). Info-ZIP's piped ZIP64 output (`zip -fz -` into a pipe) is refused: its end record
  gives the central directory's offset as 0xFFFFFFFF with no ZIP64 locator, so the offset is
  unknown. Info-ZIP's `unzip`, 7-Zip, bsdtar, Python's `zipfile` and `java.util.zip` refuse it
  too.
- CAB: without a `VolumeResolver`, files that span cabinets are listed, but a read fails.
- WIM: reparse data other than a symbolic link's or junction's target is not exposed. A split
  WIM opens only on its first part, and without a `VolumeResolver` data in the other parts fails
  to read.
- ISO 9660: zisofs2 files compressed with anything but zlib. They are listed, but a read fails.
- UDF: named streams and extended attributes are not read (device numbers included).
- RAR: encryption from RAR 1.5 and 2.0 (before RAR 3.x's AES), RAR 7's dictionaries over 4 GiB,
  and archives whose RAR5 key derivation asks for more than 2^24 rounds (RAR writes 2^15).
  A member that continues in a
  missing volume, or began in a volume before the one opened, is listed, but a read fails.
- XAR: signatures are not verified. Checksum styles other than SHA-1, MD5 and SHA-2 (none that
  Apple's xar or libarchive write) go unchecked.
- LHA: `-lh3-` members are listed, but a read fails (no permissively licensed description or
  decoder of it was found). Self-extracting archives are read when opened as `lha`, but not sniffed. MacLHA's MacBinary-wrapped members read as stored,
  with their MacBinary header.
- RPM: signatures are not verified. File digests other than MD5, SHA-1 and SHA-2 (SHA-3, which
  rpmbuild does not offer for files) go unchecked.
  Payload compressors other than gzip, bzip2, xz, LZMA and zstd, and payload formats other than
  cpio (delta RPMs) are refused. `%ghost` files are in no payload and are not listed.
- DMG: APFS, FAT and other file systems are not read: their partitions are listed as raw
  images. Encrypted images, sparse images and bundles, and images without an XML property list
  (before Mac OS X 10.2) are refused. An image whose first chunk is raw data starting with none
  of the bytes the sniffer looks for is not sniffed; name the format `dmg` to open it.
- SquashFS: extended attributes outside the `user.`, `trusted.` and `security.` namespaces are
  not listed.
- HFS+: the journal is not replayed, and the journal files and private folders are not listed.
  `decmpfs` types other than 1, 3, 4, 7, 8, 11 and 12 are listed, but a read fails. Extended
  attributes stored in extents are not read. HFS (Mac OS Standard) volumes are refused.
  Directory hard links (Time Machine) are listed as empty folders.

Refused on in-place edit (`ZipEditor`): split and spanned ZIP archives, an encrypted central
directory, and appending a name the archive already holds. Encrypted members are kept as
they are.

Refused on write:

- CAB: Quantum folders, reserve areas and directories (CAB stores none; `strict` refuses them),
  links, devices and FIFOs; names with `..` or a backslash, or of 256 bytes or more; files
  over 0x7FFF8000 bytes and more than 65535 files. MSZIP refuses levels above 9 and preset
  dictionaries.
- WIM: symbolic links and other reparse points, devices, FIFOs and sockets; LZMS and solid
  resources, integrity tables, boot images and split WIMs are not written. Modes, owners, change
  times and extended attributes are dropped (`strict` refuses them). A WIM has one compression,
  so an entry is that or `STORE`.
- XAR: signatures, the creation time of the archive and sub-second times are not written; the
  creation time of members, Windows attributes and comments are dropped (`strict` refuses them).
  The heap is built in memory before the table of contents that precedes it.
- LHA: hard links, devices, FIFOs and sockets; names with `|` (and at levels 0 and 1 with `\`),
  and names too long for a level 0 or 1 header. Access, change and creation times, Windows and
  extended attributes, comments, ids above 65535, times outside 1970 to 2106, and at level 0
  owner names are dropped (`strict` refuses them). Each member is coded in memory, since its
  header gives the coded size.
- RPM: signatures, scriptlets, triggers, file attributes such as `%config` and the 64-bit size
  tags are not written. Numeric uid and gid (RPM keeps names), access, change and creation
  times, times outside 1970 to 2106, Windows and extended attributes and comments are dropped
  (`strict` refuses them); device numbers above 255 are refused. The payload is one
  compression, so an entry is that one; it is built in memory, since the headers before it give
  its digest.
- HFS+: owner and group names, Windows attributes, comments, the archive comment, times outside
  1904 to 2040 and extended attributes larger than 3802 bytes are dropped (`strict` refuses
  them); device numbers above 8 and 24 bits, names longer than 255 UTF-16 units and names that
  are equal once decomposed (and, on HFS+, case folded) are refused. Every fork is one extent,
  no journal is written, and files are not compressed with `decmpfs`.
- DMG: LZMA (`ULMO`) and ADC chunks are not written, nor APM or MBR partition maps, the `plst`
  resource, sparse or encrypted images, or license agreements.

ArchiveKodec reads RAR from RARLAB's published format description, and RAR 1.5 to 2.9
compression and RAR 3.x encryption from The Unarchiver's XADMaster (used with its copyright
holders' permission), not from UnRAR source. It will never create RAR archives. ACE, StuffIt
and ALZ are proprietary with no clean reference, so they are out of scope.

## Sniffing

```kotlin
ArchiveKodec.sniff(header)     // ArchiveFormat.ZIP, TAR, GZIP and so on
ArchiveKodec.sniff(source)     // reads the first 512 bytes of a RandomAccessSource
```

The sniffer recognizes ZIP, TAR, ar, cpio, gzip, zlib, bzip2, xz, lzip, zstd, LZ4, lzop, Unix compress, 7z, RAR,
ISO 9660, CAB, WIM, SquashFS, XAR, LHA, RPM, DMG, HFS+ and framed Snappy. It never returns brotli or LZMA, because raw
Snappy and brotli have no signature and an LZMA header is not reliable.

- A match is evidence of the format, not a full check. The reader or codec checks the rest.
- ISO 9660 keeps its `CD001` signature at byte 32769. A source sniff reads those five bytes
  only when the first 512 bytes are all zero or end in an MBR boot signature, as ISO images
  do. UDF-only images are named ISO9660 by their `BEA01` volume recognition sequence at the
  same offset.
- HFS+ keeps its `H+` or `HX` signature at byte 1024. A source sniff reads it only when the
  first 512 bytes are all zero or start with the `LK` boot block signature, and before TAR, which
  would take the zeros for an empty archive.
- A DMG is known by the `koly` trailer in its last 512 bytes. A source sniff reads it first,
  before any other rule, but only when the first bytes can start a disk image's first chunk:
  zeros, a master boot record or driver descriptor map, a zlib, bzip2, xz, LZMA or LZFSE
  stream, or a first byte of 0x80 or more (an ADC literal run or x86 boot code).
- A complete TAR header with a valid checksum wins over short signatures, also when a member
  name looks like another format. A complete zero record is an empty TAR.
- LHA has no magic number: a method such as `-lh5-` at byte 2 and a header level of 0 to 3 at
  byte 20 name it. It is tried after every other archive signature and before zlib's two-byte
  header.
- ZIP needs a complete four-byte signature. bzip2 needs a level digit and a complete first
  block or end marker.
- zlib checks the header and rejects a reserved first block type.
- LZ4 shares its skippable-frame magic with zstd, so a skippable prefix alone does not name
  the format.

Sniffing does not close the source. `open` adds the ZIP footer search, ZIP's fallback probe, for an unknown header.

## Format notes

### ZIP

- ZIP and ZIP64 archives on one volume are read, with a launcher or self-extracting prefix
  before them. The end-record comment must reach the end of the file.
- Every listing compares each local header with the central directory: name bytes, method
  and flags. A contradiction throws `ArchiveFormatException`.
- Each member's header, name, extra fields and data must sit in its own range before the
  directory. An overlap throws `ArchiveFormatException`. These checks stay on under
  `ArchiveLimits.UNBOUNDED`.
- Two directory records may point at one local header when they agree on the method, flags
  and sizes. Each reads the same bytes, as its own read. Records that disagree throw
  `ArchiveFormatException`.
- An entry whose sizes and CRC-32 appear only in the data descriptor after its data (flag bit
  3, with zeros in the directory) lists with a size and compressed size of -1 and no CRC-32.
  A read finds a DEFLATE entry's end where its stream ends, and a stored entry's end by a scan
  for a descriptor whose sizes and CRC-32 match the bytes before it. Neither reads past the
  next local header. Only stored, DEFLATE and Deflate64 entries that are not encrypted can be
  read this way.
- The legacy methods of PKZIP 0.9 to 1.1, Shrink (1), Reduce (2 to 5) and Implode (6), are
  read by `archivekodec-zip` itself, after PKWARE's APPNOTE 6.3.10 sections 5.1 to 5.3, with
  any registry; a registry that binds one of these method numbers replaces the built-in
  decoder. Reduce and Implode have no end marker, so they need the declared size: an entry sized
  only by a data descriptor is refused. Shrink's partial clear frees every leaf of the code
  table, as the note says and 7-Zip does; Info-ZIP UnZip frees only the codes up to the last one
  assigned, which differs only for a stream that clears before the table is full. PKZIP 1.01
  and 1.02 Implode streams written with those versions' minimum-match bug are not recognized.

### TAR

- A pathname prefix is read only from a header with the complete six-byte `ustar\0` marker.
  A GNU long-name record replaces the base name and the prefix.
- Every nonzero header checksum is checked, as an unsigned sum or as the old signed sum. An
  archive can end without its two zero blocks, and an empty source is an empty archive.
- pax `x` records apply to the next member and `g` records to every later member. `path`,
  `size` and `mtime` replace the ustar fields, and names are UTF-8 unless
  `hdrcharset=BINARY`. Every TAR reader refuses a pax header above 16 MiB with
  `ArchiveUnsupportedException`, and a GNU long name or long link record above 1 MiB with
  `ArchiveFormatException`.
- Sparse members (GNU `S`, and pax GNU sparse 0.0, 0.1 and 1.0) list their full `size`, with
  `compressedSize` for the stored bytes, and read with zero-filled holes. Holes count toward
  `maxUncompressedBytes`. For the ratio, a sparse member's full size is measured against the
  larger of its stored bytes and the whole archive's size.

### cpio

- Hard links share the last nonempty stored body of their group, and every alias reports the
  full size.
- A read of a `crc` record checks the unsigned byte sum of its body modulo 2^32. That sum is
  not `ArchiveEntry.crc32`.
- Empty input, or an unknown magic before the trailer, throws `ArchiveFormatException`.

### ar

- GNU and COFF long names resolve through the `//` table. A GNU name ends with `/\n`, and a
  COFF name ends with NUL and keeps a stored trailing slash.
- A BSD `#1/n` name takes the first `n` bytes of the member, and the reader removes them from
  the payload. The BSD symbol index (`__.SYMDEF` and its variants) is skipped when it comes
  first.

### ISO 9660 writing

- `IsoWriter` writes the volume descriptors, path tables and directories first, then each file's
  data in entry order, to a `RandomAccessSink` or to a `ByteArray`. Volume times come from
  `IsoWriter.Options.time` (unset: "not specified"), never from a clock.
- Without Rock Ridge, modes, ids, access and change times, links, devices, FIFOs and sockets are
  dropped (refused when `strict`), as are names the plain or Joliet tree cannot keep. Owner
  names, extended attributes, comments and Windows attributes other than hidden are dropped
  (refused when `strict`) with or without it.
- Refused: files of 4 GiB or more below level 3, methods other than STORE and zisofs (ZLIB,
  which needs Rock Ridge), duplicate or invalid names, and a missing or unusable boot image.
- Directories deeper than eight levels are written in place, not moved to `RR_MOVED`. One boot
  entry is written. zisofs version 2 is not written. Device numbers with a major or minor of
  256 or more are recorded as RRIP's high and low words, which Linux, libarchive and xorriso
  read as one number.

### LZ4 frames

- The decoder reads every concatenated frame and all 16 skippable-frame types, and legacy
  frames (`lz4 -l`, as the Linux kernel uses them): independent blocks of up to 8 MiB until
  the input ends or another frame begins.
- It checks the descriptor checksum, each block checksum before the block is used and the
  content checksum before it returns.
- The output cap covers all frames together, and the ratio applies to each frame.
- A frame or block that needs a dictionary reads one given to
  `FastCodecs.decoder(dictionaries)` or `Lz4.frameDecompress(…, dictionaries)`: the one with
  the frame's dictionary ID, else one without an ID. Without dictionaries it throws
  `ArchiveUnsupportedException` naming the ID; a named ID that none of the given dictionaries
  has throws `ArchiveFormatException`. The dictionary counts towards `maxDecoderMemory`.

### Snappy

The framed decoder accepts concatenated streams, repeated stream identifiers and skippable
chunks, and rejects reserved chunk types that cannot be skipped. The framed encoder writes
chunks of up to 64 KiB with masked CRC-32C checksums.
