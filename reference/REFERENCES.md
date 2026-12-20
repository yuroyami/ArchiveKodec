# ArchiveKodec porting references

The source trees under `reference/` are for study and porting only. Git ignores them, so they
are never distributed and nothing in them ships in a published artifact. Only this file is
tracked.

Every tree is under a permissive license (zlib, 0BSD, BSD, MIT or Apache-2.0), so reading it
and writing Kotlin from it is clean for an Apache-2.0 library. When a Kotlin file is a close
port of a file with its own copyright, keep the original notice in the header of the Kotlin
file.

| ArchiveKodec part | Reference tree | Key files | License |
| --- | --- | --- | --- |
| DEFLATE inflate (RFC 1951) | `zlib/contrib/puff` | `puff.c`, `puff.h`: the small reference inflater that `Inflate.kt` is ported from | zlib |
| DEFLATE encoder, gzip, zlib | `zlib` | `deflate.c`, `trees.c`, `gzlib.c`, `adler32.c`, `crc32.c` | zlib |
| DEFLATE levels 10 to 12 | [libdeflate](https://github.com/ebiggers/libdeflate) 1.26, remote | `lib/deflate_compress.c` (near-optimal parser), `lib/bt_matchfinder.h`: ported, notice kept in `NearOptimalDeflate.kt` | MIT |
| DEFLATE Zopfli mode | [Zopfli](https://github.com/google/zopfli) 1.0.3, remote | `squeeze.c`, `lz77.c`, `cache.c`, `hash.c`, `blocksplitter.c`, `deflate.c`, `katajainen.c`, `tree.c`: ported, notice kept in each `Zopfli*.kt` | Apache-2.0 |
| zstd encoder | [zstd](https://github.com/facebook/zstd) 1.5.5, remote | `lib/compress/*`: parsers, entropy stage and level tables ported, notice kept in each `Zstd*.kt` of the encoder | BSD-3-Clause |
| brotli encoder | [brotli](https://github.com/google/brotli) 1.1.0, remote | `c/enc/*`: ported quality by quality, notice kept in each file of the encoder; the dictionary hash table is copied, `static_dict_lut.h` is rebuilt from the dictionary | MIT |
| brotli encoder's log2 | [optimized-routines](https://github.com/ARM-software/optimized-routines), remote | `math/log2.c`, `math/log2_data.c`: the table-driven log2 that glibc's x86-64 libm builds with fused multiply-add, ported with its tables in `BrotliFastLog.kt` so the encoder's costs round as the reference tool's do | MIT |
| PPMd var.H encoder | 7-Zip `C/Ppmd7Enc.c` (via pyppmd 1.3.3), remote | the encoder and the 7z range encoder | public domain |
| 7z writer | 7-Zip 23.01 (the Debian `7zip` package), local; `SevenZipReader` | No writer source read. The container is written to what `SevenZipReader` reads; the coder order (packed side first), BCJ2's stream and bind-pair layout, attribute vectors and the empty archive follow what `7z a` writes, seen with `7z l -slt` and a header dump of its archives, and the result is checked with `7z t`/`7z x` and bsdtar 3.7.2 | none taken; 7-Zip (LGPL-2.1 with unRAR restriction) used as a tool only |
| 7z BCJ2 encoder | [LZMA SDK](https://www.7-zip.org/sdk.html) 25.01 (`lzma2501.7z`), remote | `C/Bcj2Enc.c` (2023-04-02) ported to `Bcj2.encode`, notice kept in `Bcj2.kt`; `C/Bcj2.h` and `CPP/7zip/Compress/Bcj2Coder.cpp` for the defaults (relative limit 0x0F000000, file size from the input size); the C encoder was built from this source to compare output byte for byte | public domain |
| 7z zstd coder (`04F71101`) | libarchive 3.7.7 `libarchive/archive_read_support_format_7zip.c`, remote; libarchive's 7z zstd test archives | Read as a description only (the method id, and that the properties, the zstd version and level, are not needed to decode); no code taken. The five-byte properties written are the layout libarchive accepts and its test archives carry. Checked by bsdtar 3.7 extracting what `SevenZipWriter` writes | BSD-2-Clause (description) |
| pax and GNU sparse 1.0 writing | POSIX.1-2008 `pax` (Extended Header), remote; the GNU tar manual's Sparse Formats appendix, remote | descriptions only; output checked against GNU tar 1.35 and bsdtar 3.7.2 | specification / GFDL documentation (read, not copied) |
| DEFLATE length-limited codes | [Zopfli](https://github.com/google/zopfli/blob/df1517dd8518113a245e4d203a04b8a0e02ab493/src/zopfli/katajainen.c), remote | `katajainen.c`: package-merge and weighted-cost answers. The Kotlin builder is an independent implementation | Apache-2.0 |
| LZMA, LZMA2, xz | `xz-java/src/org/tukaani/xz` | `lzma/LZMADecoder.java`, `lzma/LZMAEncoder*.java`, `rangecoder/*`, `lzma/Optimum.java`, `BlockInputStream.java`, `XZInputStream.java`, `DeltaCoder.java`, the BCJ `*Options.java` | 0BSD |
| bzip2 | `commons-compress/.../compressors/bzip2` | `BZip2CompressorInputStream.java` (decode), `BZip2CompressorOutputStream.java` and `BlockSort.java` (encode) | Apache-2.0 |
| bzip2 block sort | [AtCoder Library](https://github.com/atcoder/ac-library), remote | `atcoder/string.hpp`: `sa_is` (SA-IS, Nong, Zhang and Chan 2009) ported to `SuffixArray.kt`, source noted in its header | CC0-1.0 |
| zstd | `zstd/doc` and `zstd/lib` | `doc/zstd_compression_format.md` (the RFC 8878 text), `doc/educational_decoder/zstd_decompress.c` | BSD-3 |
| LZ4 (block and frame) | `lz4/lib` | `lz4.c`, `lz4frame.c`, `lz4.h` and `doc/*_format.md` | BSD-2 |
| brotli | `brotli/java/org/brotli/dec` | The Java decoder: `Decoder.java`, `BitReader.java`, `Dictionary.java` | MIT |
| Snappy | `snappy` | `snappy.cc`, `snappy-internal.h` and `format_description.txt` | BSD-3 |
| ZIP, TAR, ar, cpio, 7z | `commons-compress/.../archivers` | `zip/*`, `tar/*`, `ar/*`, `cpio/*`, `sevenz/*`. The LZMA of 7z comes from xz-java | Apache-2.0 |
| ZIP Shrink, Reduce, Implode | [PKWARE APPNOTE.TXT](https://pkware.cachefly.net/webdocs/casestudies/APPNOTE.TXT) 6.3.10 sections 5.1 to 5.3 (read as 6.3.11, whose text there is unchanged), remote; Info-ZIP [UnZip 6.0](https://github.com/madler/unzip), remote | APPNOTE: the decoders are written from it. UnZip: `unshrink.c` and `explode.c` consulted for what the note leaves open (each Kotlin file says which); `unreduce.c` is an empty stub. Nothing is ported | APPNOTE: PKWARE's terms; Info-ZIP license (BSD-like) |
| ISO zisofs, UDF | ECMA-167 3rd edition; OSTA UDF 2.60; libarchive v3.7.7 `libarchive/archive_read_support_format_iso9660.c`, remote; xorriso 1.5.6 output; Linux kernel `fs/udf`, remote | UDF written from ECMA-167 and OSTA UDF 2.60. zisofs v1 written from libarchive's reader read as a format description (no code taken). zisofs2 written from the bytes xorriso 1.5.6 writes. Where writers put the VAT (last sectors) follows the Linux kernel's UDF behaviour as a description only (no code taken) | ECMA/OSTA specifications; BSD-2-Clause (description); GPL-2.0 (description only) |
| ISO 9660 writing | ECMA-119 4th edition; IEEE P1281 (SUSP 1.10) and P1282 (RRIP 1.10) drafts; El Torito Bootable CD-ROM Format Specification 1.0; Microsoft Joliet specification; the boot information table as the syslinux (ISOLINUX) documentation describes it, remote; libisofs/xorriso 1.5.6 and genisoimage 1.1.11 (cdrkit) behaviour | `IsoWriter` is written from the specifications. libisofs, xorriso and genisoimage were used only as test oracles and for behaviour (the 8:8 PN encoding Linux and libarchive read, CE areas within one sector); no code taken. Linux kernel `fs/isofs` behaviour (name from the last extent's record) likewise | ECMA/IEEE/Phoenix-IBM specifications; GPL-2.0 (behaviour only) |
| CAB Quantum | Matthew Russotto, [Quantum compression format](http://www.russotto.net/quantumcomp.html), remote; libmspack 0.11alpha, remote | Russotto: models, slot tables, arithmetic coder, CAB framing; `Quantum.kt` and the test writer `QuantumCabinet.kt` are written from it. libmspack `mspack/qtmd.c` and `cabd.c` (LGPL-2.1): read as a description only for model sizes, sort order and per-block framing, no code taken | Russotto: no license stated (format description); LGPL-2.1 (description only) |
| WIM LZMS and solid resources | [wimlib](https://wimlib.net) 1.14.4, remote | `src/compress_common.c`: the Huffman code-length construction ported into `LzmsCode.kt`, MIT notice kept there. `src/lzms_decompress.c`, `src/lzms_common.c`, `src/resource.c`, `src/blob_table.c`, `src/dentry.c` (LGPL-3.0-or-later): read as a description only, no code taken | MIT (`compress_common.c`); LGPL-3.0-or-later (description only) |
| WIM symbolic links and junctions | Microsoft [MS-FSCC] 2.1.2.4 and 2.1.2.5 (the symbolic link and mount point reparse data buffers); wimlib 1.14.4 behaviour, remote | The reparse data layout from MS-FSCC; that wimlib stores it without the 8-byte reparse header and what `wimlib-imagex apply` makes of a target (prefix and drive stripped, '\\' as '/') from its output only, used as a test oracle; no code taken | Microsoft Open Specifications; LGPL-3.0-or-later (behaviour only) |
| LZFSE and LZVN decode | [lzfse](https://github.com/lzfse/lzfse) 1.0 (commit e634ca58b482), remote | `src/lzfse_decode_base.c`, `lzfse_fse.c`, `lzfse_fse.h`, `lzfse_internal.h`, `lzvn_decode_base.c`: ported into `LzfseDecoder.kt` and `Lzvn.kt`, notice kept there | BSD-3-Clause |
| LZFSE and LZVN encode | [lzfse](https://github.com/lzfse/lzfse) 1.0 (commit e634ca58b482), remote | `src/lzfse_encode.c`, `lzfse_encode_base.c`, `lzfse_encode_tables.h` (the symbol tables, checked equal to a search of the base values), `lzfse_fse.c`, `lzfse_fse.h`, `lzvn_encode_base.c`, `lzvn_encode_base.h`, `lzfse_main.c` (how the tool sizes its output): ported into `LzfseEncoder.kt` and `LzvnEncoder.kt`, notice kept | BSD-3-Clause |
| LHA/LZH, LArc decoders and headers | [lhasa](https://github.com/fragglet/lhasa) (commit 75ed83559f23), remote | `lib/lh_new_decoder.c`, `lh1_decoder.c`, `lz5_decoder.c`, `lzs_decoder.c`, `tree_decode.c`, `bit_stream_reader.c`, `crc16.c`, `lha_file_header.c`, `ext_header.c`: ported into `LhaDecoders.kt` and `LhaReader.kt`, notice kept there; `test/archives/*` checked in as fixtures | ISC |
| LHA `-lh5-` to `-lh7-` encode, headers on write | lhasa (commit 75ed83559f23), remote | `lib/lh_new_decoder.c`, `tree_decode.c`, `lha_file_header.c`, `ext_header.c`: read as the description of what a decoder takes (the block layout, the canonical code order, the run-length coded code lengths, the level 0 to 2 headers and the symbolic link names); `LhaEncoder.kt` and `LhaWriter.kt` are written anew, since lhasa has no encoder | ISC |
| LHA `-pm1-`, `-pm2-` | lhasa (commit 75ed83559f23), remote | `lib/pm1_decoder.c`, `pm2_decoder.c`, `pma_common.c`: ported into `LhaDecoders.kt`, notice kept there | ISC |
| LHA `-lh2-` | [compcol](https://github.com/KarpelesLab/compcol) 0.8.3, remote | `src/lha/dynamic_huff.rs` (its authors describe it as written clean-room from a description): ported into `Lh2Decoder.kt`, MIT notice kept there | MIT |
| LHA UTF-16 names | libarchive 3.7.7 `libarchive/archive_read_support_format_lha.c`, remote | Read as a description only (extended headers 0x44 and 0x45 hold UTF-16LE file and directory names); no code taken. Checked against bsdtar on libarchive's `test_read_format_lha_filename_utf16.lzh` | BSD-2-Clause (description) |
| LZX and XPRESS encoders | wimlib 1.14.4, remote | `src/lzx_compress.c`, `src/xpress_compress.c`, `src/lzx_common.c` (LGPL-3.0-or-later): read as a description only (block splitting, cost models, level to search depth), no code taken. `src/compress_common.c` and the match finders (MIT) were not ported. Checked by decompressing with libwim through a C harness, and by cabextract through `CabWriter` | LGPL-3.0-or-later (description only) |
| LZNT1, XPRESS Huffman (format and examples) | Microsoft [MS-XCA] Open Specification, remote | Sections 2.1 to 2.5 (formats) and 3.2, 3.3 (examples, checked in as test vectors in `MsCodecsTest`) | Microsoft Open Specifications Promise |
| LZO1X-1, LZO1X-999 and lzop levels | LZO 2.10 `minilzo`, `lzo1x_9x.c`; lzop 1.04, remote | Read as a description only (instruction encoding, the levels and header method bytes); no code taken. One `lzop -9` block is a test fixture. Checked by `lzop -t` and liblzo2's `lzo1x_decompress_safe` | GPL-2.0-or-later (description only) |
| CAB writer | Microsoft's Cabinet File Format (MS-CAB), remote; libmspack `cabd.c` (LGPL-2.1) | The structures and continuation flags; libmspack read as a description only (what cabextract accepts: complete Huffman codes in MSZIP, the split-block layout), no code taken | Microsoft Open Specifications; LGPL-2.1 (description only) |
| WIM writer | The WIM layout as `WimReader` already reads it; wimlib 1.14.4 (LGPL-3.0-or-later), remote | The order wimlib writes (blobs, metadata, resource table, XML), its directory-tree layout (each directory's run of dentries ending in an 8-byte zero, root first), how a file with named streams lists its unnamed stream, hard-link group ids and the XML elements: wimlib's `write.c`, `dentry.c`, `xml.c` and `blob_table.c` as a description only, no code taken. Checked with `wimlib-imagex verify`, `apply`, `dir --detailed` and `info`, and with 7-Zip | LGPL-3.0-or-later (description only) |
| CAB sets, split WIM | libmspack `cabd.c` (LGPL-2.1), wimlib (LGPL-3.0-or-later) | how continued folders merge and how split WIM parts reference each other: read as a description only, no code taken | LGPL (description only) |
| XAR | libarchive 3.7 `libarchive/archive_read_support_format_xar.c`, remote; Apple [xar](https://github.com/apple-oss-distributions/xar), remote | Read as a description only (header, TOC elements, heap encodings, hard links, checksum names); no code taken. MD5 is written from RFC 1321 | BSD-2-Clause (libarchive); Apple xar's own license (description only) |
| SquashFS writing | Linux kernel `Documentation/filesystems/squashfs.rst` and `fs/squashfs/squashfs_fs.h`, remote; squashfs-tools 4.6.1 (`mksquashfs`, `unsquashfs`) as installed | Read as a description only (superblock, inodes, directory headers and index, fragment, id, export and xattr tables, compressor option blocks); no code taken. `SquashfsReader` is the layout the writer follows; images from `mksquashfs` 4.6.1 were inspected as data for option-block contents and defaults, and `unsquashfs -lln` listings compared | GPL-2.0 (description only) |
| RPM | rpm.org's RPM file format and tag documentation (rpm `docs/manual/format.md`, `docs/manual/tags.md`), remote; packages written by rpmbuild 4.18.2 | Read as a description only (lead, header structure, tags, stripped cpio); no code taken. Checked against `rpm2cpio` and `cpio -idm` 2.15. For `RpmWriter`, packages from rpmbuild 4.18.2 (gzip, bzip2, xz, zstd and uncompressed payloads) were dumped as data for the tags it writes, their order and alignment, the region trailers, the `rpmlib()` requirements and the payload's cpio fields | GPL-2.0-or-later (description only) |
| DMG (UDIF) and ADC | [libdmg-hfsplus](https://github.com/planetbeing/libdmg-hfsplus), remote; Apple's `koly` trailer layout as published | `dmg/dmg.h`, `dmglib.c`, `adc.c` read as a description only (trailer, `mish` block, chunk types, ADC opcodes); no code taken. Checked against dmg2img 1.6.7 and 7-Zip 23.01. `DmgWriter` writes the same structures, its partition names and the volume at sector 40 as `hdiutil`'s GPT layout (as recalled, not checked against an `hdiutil` image, none being available) | GPL-3.0 (description only) |
| GUID partition table | UEFI Specification 2.10, chapter 5 (GUID Partition Table Disk Layout), remote | The protective MBR, GPT header and partition entry layouts and their CRC-32s, for `DmgWriter`; the Apple HFS+ partition type GUID. Checked by 7-Zip 23.01's GPT handler | Specification |
| HFS+ and HFSX | Apple [Technical Note TN1150](https://developer.apple.com/library/archive/technotes/tn/tn1150.html), remote; hfsprogs 540.1 (Apple diskdev_cmds) `include/hfs/hfs_format.h`, local download | TN1150: volume header, B-trees, catalog, extents overflow and attributes files, hard links, HFS wrapper. `hfs_format.h`: the hard-link chain fields (for the test-only writer), read as a description only, no code taken. `fsck.hfsplus` and `mkfs.hfsplus` used to check images. For `HfsWriter`, TN1150's name rules (decomposition, case-insensitive order, ignorable characters) and hard-link creation dates; HFS+'s case folding was not taken from Apple's table but found by testing every BMP character's order with `fsck.hfsplus -n` 540.1 as a black box (`HfsNames` keeps the result as a fixed table: Unicode 15.0's simple lowercase mappings without the characters it does not fold, and Georgian's old folding) | Apple technical note; APSL-2.0 (description only) |
| Unicode decompositions and case folding for HFS+ names | Unicode Character Database 3.2.0 (`UnicodeData.txt`), as Python's `unicodedata.ucd_3_2_0` holds it; Unicode 15.0's simple lowercase mappings, as JDK 21's `Character.toLowerCase` holds them | The canonical decompositions of the BMP characters macOS decomposes, and the case folding table, generated as data into `HfsNames.kt`; no code taken | Unicode License v3 (data) |
| CRC-32, CRC-32C, Adler-32, CRC-64 | `zlib` and `xz-java` | `crc32.c`, `adler32.c`, `xz-java/.../check/CRC64.java` | zlib, 0BSD |
| AES for WinZip AES and 7z AES | [BearSSL](https://bearssl.org/gitweb/?p=BearSSL;a=tree;f=src/symcipher), remote | `aes_ct.c`, `aes_ct_enc.c`, `aes_ct_dec.c`, `aes_ct_cbcdec.c`: the bitsliced AES that `ConstantTimeAes.kt` is ported from | MIT |

LZW, PackBits, PalmDOC and HUFF/CDIC are written from their format descriptions, with no
reference tree: LZW from ISO 32000-1 (7.4.4), TIFF 6.0 (section 13) and GIF89a (appendix F),
PackBits from TIFF 6.0 (section 9) and ISO 32000-1 (7.4.5), PalmDOC and HUFF/CDIC from the
MOBI format description on the MobileRead wiki. HUFF/CDIC moved here from KitePDF's MOBI
reader, by the same author. The HUFF/CDIC encoder is written from the decoder's reading of the
records (the inverted canonical code, the cache and base tables, CDIC phrase headers), with no
other source. Calibre's `calibre/ebooks/mobi/huffcdic.py` (GPL-3.0) was read as a description
only, no code taken; `HuffCdicCalibreInteropTest` runs an installed Calibre as an oracle. The JDK's ImageIO GIF and TIFF plugins check LZW and PackBits in
both directions (`ImageIoOracleTest`).

PPMd is ported from `Ppmd7.c` and `Ppmd8.c` of Igor Pavlov's LZMA SDK, which are in the public
domain. That tree is not kept under `reference/`.

## RAR, ACE, StuffIt and ALZ

The UnRAR license forbids using its source to build a RAR-compatible archiver, so no RAR or
UnRAR source is fetched here. ArchiveKodec reads the RAR container from RARLAB's published
format description, and it will never create RAR archives. Never add RAR, ACE, StuffIt or ALZ
source to this folder. ACE, StuffIt and ALZ are proprietary with no clean reference, so they
are out of scope.

Never read UnRAR source, or code that carries the unRAR restriction, such as the RAR decoders
in 7-Zip and p7zip.

### The one exception: libarchive's RAR4 reader, at v3.5.2

The owner approved one RAR4 decompression reference in
[#154](https://github.com/yuroyami/ArchiveKodec/issues/154):
`libarchive/archive_read_support_format_rar.c` (BSD-2, Copyright 2011 Andres Mejia), **at
libarchive v3.5.2**, the last release before commit `d7fec62` (January 2022). Read that
revision only.

Why it qualifies, from libarchive's
[issue 151](https://github.com/libarchive/libarchive/issues/151), where the project discussed
RAR support:
- **No UnRAR readers.** In 2009 its maintainer barred anyone who had read UnRAR source from
  working on its RAR support, and kept the code BSD-licensed.
- **Its source was The Unarchiver.** The 2011 patch drew on The Unarchiver, which, the patch's
  author wrote, its author implemented from scratch and gave permission to relicense as BSD.
- **What it covers:** LZSS and PPMd (variant H, through libarchive's copy of the public-domain
  LZMA SDK).

Why later revisions are excluded:
- **Unclear provenance.** `d7fec62` ([pull request
  1503](https://github.com/libarchive/libarchive/pull/1503)) added RAR filter support. Its
  author described the code as moved from unarr, which is LGPL and derived from The
  Unarchiver. The VM part was removed before the merge, but nothing records where the
  remaining filter code came from.
- **What that leaves out:** RAR4 filters (x86, delta, audio, RGB and Itanium). They come from
  XADMaster instead, below.

### XADMaster's RAR decoders, ported with permission

XADMaster, the library behind The Unarchiver (LGPL-2.1, Copyright 2017-present MacPaw Way Ltd.,
originally written by Dag Ågren), is approved as the reference for the RAR 1.5, 2.0 and 2.9
(RAR 3.x and 4.x) decompressors, including the filters, the RAR virtual machine and the audio
filter. On 2026-11-20 the owner obtained permission from both Dag Ågren and MacPaw to port that
code to Kotlin under Apache-2.0. Both waived credit, so the ported files carry this project's
license only. This entry is the provenance record, kept as for every other source.

The files are `XADRAR15Handle.m`, `XADRAR20Handle.m`, `XADRAR30Handle.m`, `XADRARFilters.m`,
`RARVirtualMachine.c`, `XADRARVirtualMachine.m`, `RARAudioDecoder.c` and the RAR range coder
of its PPMd variant H, at XADMaster commit `7cb9ee0` (2026-09-21). It is not kept under
`reference/`; read it from a separate clone. libarchive's 2011 reader drew on the same code.

Stage 7 step 9 ported, at the same commit and under the same permission:
- `codec/rar/Rar15Unpacker.kt` from `XADRAR15Handle.m`;
- `codec/rar/Rar20Unpacker.kt` from `XADRAR20Handle.m`, with RAR 2.0's audio predictor from
  `RARAudioDecoder.c`;
- `codec/rar/RarBitInput.kt`: the canonical prefix codes as `XADPrefixCode.m` builds them, and
  the LZ window the handles above use (`LZSS.h`, `LZSS.c`);
- `archive/rar/RarCrypto.kt`, RAR 3.x encryption (`Rar4Crypto`, `RarSha1`): the AES-128 key and
  IV derivation from `XADRARAESHandle.m` and the SHA-1 variant of early RAR 3 versions from
  `RARBug.c`.

`XADRARParser.m` and `XADRARInputHandle.m` were read for how RAR 2.x and 3.x volumes and
encrypted headers are laid out (a split member's per-part CRC, encrypted header padding, the
RAR 1.5 solid flag); `RarReader.kt` is written from that and RARLAB's technote, not ported.
`XADRAR5Parser.m` and `XADRAR50Handle.m` were not read.

### RAR5 encryption

`archive/rar/RarCrypto.kt` (`Rar5Crypto`) is written from RARLAB's technote, which gives the
records (AES-256-CBC, PBKDF2-HMAC-SHA256 with a 16-byte salt and 2^n rounds, a password check
value, IVs per file and per header, tweaked checksums) but refers to UnRAR source for how the
check value and the checksum key are derived. Those were found by testing candidates against
archives with known passwords (see `archivekodec/testResources@jvm/rar`): the key is PBKDF2's
output after 2^n rounds, the checksum key after 2^n + 16 and the check value after 2^n + 32,
each 32-byte value XOR-folded (to 8 bytes for the check value, whose last 4 bytes of the
record are the first 4 of its SHA-256; to 4 bytes of HMAC-SHA256 over the CRC-32 for a
tweaked checksum). No UnRAR, 7-Zip or libarchive RAR5 source was read.

### RAR5 BLAKE2sp

`archive/rar/Blake2sp.kt` is written from RFC 7693 (BLAKE2s) and the BLAKE2 paper's parallel
mode (Aumasson, Neves, Wilcox-O'Hearn and Winnerlein, *BLAKE2: simpler, smaller, fast as MD5*,
2013: eight leaves with fanout 8, depth 2 and inner length 32, the input's 64-byte blocks taken
in turn, the last leaf and the root marked as last nodes). The message schedule table was
checked against BouncyCastle's `Blake2sDigest` (MIT, a jar on this machine, constants only). The
digests match Python's `hashlib.blake2s` with BLAKE2sp's tree parameters, which gives the
reference's published empty-input value. The technote names BLAKE2sp for the hash record. The
tweak for an encrypted member (HMAC-SHA256 of the digest under the checksum key, the CRC-32
tweak's key) was found by testing against rarfile's `rar5-psw-blake.rar`.

### RAR test archives

Third-party archives in `archivekodec/testResources@jvm/rar`, used unmodified as data (its
README lists each): libarchive's test suite at commit `677358b49bbf` (BSD-2-Clause),
SharpCompress's `tests/TestArchives/Archives` at commit `70fef85ce055` (MIT), and the Python
rarfile module's `test/files` at commit `d2f7df6fc843` (ISC). No RAR program was used to make
or check them; 7-Zip 23.01 and unar 1.10.1 extracted them for comparison.

### RAR5 decompression

`codec/rar/Rar5Unpacker.kt` (commit `23a034d`) was written in an earlier AI-assisted session,
and no reference was recorded for it. RARLAB's description covers the container, not the
compression algorithm. libarchive's RAR5 reader,
`archive_read_support_format_rar5.c` (BSD-2, Copyright 2018 Grzegorz Antoniak), does **not**
qualify as a reference. In its [pull request 1061](https://github.com/libarchive/libarchive/pull/1061)
(September 2018) the author wrote that its block decompression "was written according to
`libunrar`'s structures", and do not read it.

The decoder's provenance therefore stays undocumented. It is kept, disclosed in `NOTICE`, for
three reasons:
- **It never writes RAR.** The UnRAR license forbids building a RAR-compatible archiver, and
  ArchiveKodec only reads.
- **It is checked against `unrar`.** It decodes byte for byte the same as `unrar x`.
- **It can be left out.** In the approved module layout, RAR is its own artifact. A consumer
  that needs a strict provenance policy leaves that artifact out.

## Refresh

```bash
cd reference
for d in zlib xz-java commons-compress lz4 zstd brotli snappy; do
    git -C "$d" pull --ff-only --depth 1
done
```

## Porting rules

1. Read the reference and write Kotlin from understanding. Do not copy Apache or BSD source
   line by line into an Apache-2.0 file unless you also carry its notice. Every altered port
   keeps its original notice. The `puff` translation uses the zlib license, not a
   public-domain dedication.
2. Test against the output of the real tools. Decode bytes that `gzip`, `xz`, `zstd`, `lz4`
   and `bzip2` produced, and assert exact round trips.
3. Never read RAR, ACE or StuffIt sources.
