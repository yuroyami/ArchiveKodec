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
13. **Close**: `docs/formats.md` with no "No" outside RAR, the differential lane covering every
    writer, and the size budgets checked: the plain-zlib and basic-ZIP profiles are unchanged,
    since new writers live in their format modules and methods are bound through D1.
