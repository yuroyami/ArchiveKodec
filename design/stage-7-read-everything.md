# Stage 7: read everything real tools produce

Issue #154, Stage 7. Done when the "Refused on read" lists in `docs/formats.md` hold only the
items under the issue's "Out of scope": writing RAR, ACE, StuffIt and ALZ, PKWARE strong
encryption with ZIP methods 96 and 97, and VHD, VMDK, MSI and zpaq.

## Where it is

Refused today, from `docs/formats.md` and the readers:

| Area | Refused |
| --- | --- |
| Branch filters | RISC-V (xz, 7z, SquashFS); everything else, x86 with a start offset included, is read |
| 7z | BCJ2, multi-volume archives (`.7z.001`) |
| ZIP | Shrink (1), Reduce (2 to 5), Implode (6), split and spanned archives (`.z01`, `.zip.001`); PKWARE strong encryption, compressed patched data and masked headers stay out |
| RAR | RAR 1.5 and 2.0 compression, RAR4 filters without a reference, RAR5 and RAR4 encryption, multi-volume archives, encrypted headers |
| Codecs | zstd dictionaries, LZ4 supplied dictionaries, PPMd freeze restore, brotli large window |
| CAB | Quantum, files spanning cabinets |
| WIM | LZMS, solid `.esd`, alternate data streams and reparse points as entries |
| ISO | UDF, zisofs |
| New formats | LHA/LZH, XAR, LZFSE and LZVN, RPM, DMG |

Done already: cpio's old binary dialect; Unix compress, lzip and lzop.

## Design

### D1. One volume resolver

Multi-volume 7z, split ZIP, spanned CAB and multi-volume RAR share one contract in
`archive-api`, generalising ar's `ExternalMemberResolver`:

```kotlin
public fun interface VolumeResolver {
    /** Volume [index] (0 is the one the reader was opened on), or null when it does not exist. */
    public fun volume(index: Int): RandomAccessSource?
}
```

Each reader takes it as an option. It names volumes by its own rule: 7z `name.7z.002`, ZIP
`name.z01` then `name.zip`, RAR `name.part2.rar` or `name.r00`, CAB from the `szCabinetNext`
field. `archivekodec-io` supplies a resolver over sibling files. A `ConcatenatedSource` joins
volumes into one `RandomAccessSource` with the logical offsets each format needs (7z and split
ZIP are byte splits; RAR and CAB are sequences of self-describing parts and use the resolver
per volume). Limits count the joined size. A missing volume fails with its name.

### D2. References

Every new decoder names a clean reference in `reference/REFERENCES.md` before code is written:

| Feature | Reference |
| --- | --- |
| RISC-V filter | xz 5.6 `src/liblzma/simple/riscv.c` (0BSD) |
| BCJ2 | LZMA SDK `Bcj2.c` (public domain) |
| Shrink, Reduce, Implode | PKWARE APPNOTE 6.3.10 sections 5.1 to 5.3, checked against Info-ZIP `unshrink.c`, `unreduce.c`, `explode.c` (Info-ZIP license, BSD-like) |
| RAR 1.5, 2.0, RAR4 filters | XADMaster at `7cb9ee0`, ported with the owner's permission (already recorded) |
| RAR encryption | RARLAB's technote (RAR5: AES-256-CBC, PBKDF2-HMAC-SHA256, password check value); RAR4's key derivation (SHA-1, 2^18 rounds, AES-128) from libarchive v3.5.2's description only if its provenance check covers it, else from XADMaster |
| zstd dictionaries | RFC 8878 section 5 and zstd's `zdict.c` for training (BSD) |
| LZ4 dictionaries | LZ4 frame format (dictionary ID) and `lz4frame.c` (BSD-2) |
| PPMd freeze | 7-Zip's `Ppmd8.c` restore method 2 (public domain) |
| brotli large window | the large-window draft and `brotli` 1.1 decoder (MIT) |
| Quantum | Matthew Russotto's Quantum notes; the libmspack `qtmd.c` (LGPL-2.1) as a description only (the CAB SDK notes were not found) |
| LZMS, ESD | wimlib `lzms_decompress.c` (license of that file to confirm: wimlib states some compression files are also MIT; otherwise a description only) |
| UDF | ECMA-167 and OSTA UDF 2.60 |
| zisofs | the zisofs format note in `mkzftree`/libarchive (BSD-2) |
| LHA | the LHA format notes and lhasa (ISC) |
| XAR | the XAR specification and libarchive's `xar.c` (BSD-2) |
| LZFSE, LZVN | Apple's `lzfse` (BSD-3) |
| RPM | the RPM file format documentation; the payload is cpio |
| DMG | the UDIF notes in libdmg-hfsplus (GPL, description only) and Apple's published `koly` layout; HFS+ from Apple TN1150 |

The license column is checked against NOTICE when each lands.

### D3. Decoder memory and time

Every new decoder declares its worst-case memory to `ArchiveLimits.maxDecoderMemory` before
allocating (the Stage 8 rule, applied from the start) and streams through `LzOutput` or a
`ByteSink`. Implode's sliding window is 8 KiB, Reduce's 4 KiB, Quantum's up to 2 MiB, LZMS's
up to the chunk size, LZFSE's the block size.

### D4. New formats as modules

Each new archive format gets its own module under the Stage 3 rules, registered in the
umbrella: `archivekodec-lha`, `archivekodec-xar`, `archivekodec-rpm` (depends on cpio and the
codecs its payload names), `archivekodec-dmg` (UDIF; zlib, bzip2, LZFSE and ADC chunks; the
HFS+ and APFS file systems inside are listed through a sub-reader, HFS+ first). LZFSE and LZVN
are codecs in `archivekodec-lzfse`, used by XAR and DMG. The sniffer learns each signature.

### D5. Proof

Each feature reads fixtures written by the real tool, generated by the differential lane when
the tool is installed (`xz --riscv`, `7z a -v1m`, `zip -s 64k`, `zip -0`/Info-ZIP `-Z` legacy
methods via `pkzip` fixtures checked in, `rar` fixtures supplied by the owner,
`zstd --train`, `lz4 -D`, `gcab -c`, `wimlib-imagex capture --solid`, `xorriso -as mkisofs
-zisofs`, `mkudffs`, `lha a`, `xar -c`, `lzfse -encode`, `rpmbuild`, `hdiutil` fixtures checked
in). A fixture the CI cannot generate is checked in with its generating command and tool version.

## Plan

1. **RISC-V filter** (S): decoder and encoder (the encoder for Stage 6 symmetry) in `Bcj.kt`,
   wired into xz, 7z and SquashFS; read back by `xz --riscv`.
2. **BCJ2 decode** (M): four input streams in the 7z folder graph, its range coder; fixtures by
   `7z a -m0=BCJ2 -m1=LZMA ...` on an x86 binary.
3. **Volume resolver** (M): D1, `ConcatenatedSource`, the `io` sibling resolver; 7z
   multi-volume and split ZIP first (byte splits), with fixtures by `7z -v` and `zip -s`.
4. **ZIP legacy methods** (M): Shrink (LZW with partial clearing), Reduce (probabilistic
   follower sets, factors 1 to 4), Implode (Shannon-Fano trees, 4 or 8 KiB window, 2 or 3
   trees); checked-in fixtures from PKZIP 1.x and 2.x with their CRCs.
5. **Codec gaps** (L): zstd dictionaries (`ZstdOptions.dictionary` for decode and encode,
   `ZstdDictionary.train(samples, size)` after `zdict.c`'s COVER), LZ4 dictionary IDs and
   supplied dictionaries, PPMd var.I restore method 2 (freeze), brotli large window (window
   up to 30 bits, behind an option, since it breaks RFC 7932).
6. **CAB** (M): Quantum (levels 1 to 7) and files spanning cabinets through D1.
7. **WIM** (L): LZMS chunks and solid resources (`.esd`), alternate data streams as entries
   (`file:stream`, the owner's model), reparse points as raw bytes on the entry.
8. **ISO** (L): zisofs (transparent decompression of `ZF` entries), then UDF 1.02 to 2.60
   (file entries, extended file entries, allocation descriptors, metadata partition for 2.50+).
9. **RAR** (XL), each against the references in D2:
   a. multi-volume RAR4 and RAR5 through D1, with members split across volumes;
   b. RAR5 encryption: file data, encrypted headers, the password check;
   c. RAR4 encryption (AES-128, its SHA-1 derivation), if a reference qualifies;
   d. RAR 1.5 and 2.0 compression (including RAR 2.0 audio and multimedia), and the RAR4
      filters from XADMaster;
   fixtures from the owner, since RAR is not installed in CI.
10. **New formats** (M each, DMG L): LHA/LZH (`-lh0-` to `-lh7-`, `-lzs-`, `-lz5-`, header
    levels 0 to 3), XAR (TOC zlib XML, gzip, bzip2, xz, LZFSE data, checksums), LZFSE and LZVN
    codecs, RPM (lead, signature and header, payload in cpio with gzip, bzip2, xz, zstd),
    DMG (UDIF `koly` trailer, `blkx` plist, chunk types, HFS+ listing).
11. **Close**: `docs/formats.md` refused lists match "Out of scope", the compliance matrix has
    a row for each feature, and size budgets hold (each new format is its own module).

## Progress

- Step 1 (RISC-V) is done: `Bcj.riscVDecode` and `riscVEncode` port xz 5.6.3's `riscv.c` and
  give the same bytes as its C functions on 300 random inputs dense with JAL and AUIPC, with and
  without a start offset. xz, 7z (`0b`) and SquashFS read it, xz writes it
  (`BranchArchitecture.RISC_V`), and two streams from `xz --riscv` 5.6.3 are checked in
  (`XzRiscVTest`). The xz interop test covers it where the installed xz has `--riscv`.
- Step 2 (BCJ2 decode) is done: `Bcj2` after the LZMA SDK's decoder, a folder coder with four
  inputs in the 7z reader. `SevenZipBcj2InteropTest` reads back archives `7z a -mf=BCJ2` writes
  (one file per folder, solid, and `-mx=1`). BCJ2 folders are decoded whole, as other folders
  with more than one packed stream are.
- Step 4 (ZIP legacy methods) is done: Shrink, Reduce (factors 1 to 4) and Implode (both
  windows, two or three trees) from APPNOTE 6.3.10, with Info-ZIP's `unshrink.c` and `explode.c`
  consulted on the points the note leaves open. The reader decodes methods 1 to 6 itself, with any
  registry. 147 members and raw streams from Apache Commons Compress and the Rust `zip` crate
  (PKZIP, hwzip) decode with their CRC-32 and match UnZip and 7-Zip where those read them; a
  test-only compressor covers the Implode flags and Reduce factors no fixture has; about 450,000
  fuzz cases raised nothing but `ArchiveException`.
- Step 5, zstd part, is done: dictionaries (formatted and raw content) for decoding, streamed or
  whole, encoding at every level (within 2.7% smaller to 0.06% larger than `zstd -N -D`), and
  `ZstdDictionary.train`, zstd's FastCover, which picks zstd's content on 9 of 10 test sets.
  The rest of step 5 is done too: LZ4 dictionaries both ways with frame dictionary IDs
  (`lz4 -D` reads ours and we read its, within 1% of its size); PPMd freeze restore, byte for byte
  as 7-Zip's C code built with `PPMD8_FREEZE_SUPPORT` (stock 7-Zip refuses the method); and
  brotli large window up to 2^30, decode and encode, byte for byte as `brotli --large_window`.
- Step 7 (WIM) is done but for reparse data: LZMS chunks and solid resources (`.esd`, LZMS, LZX
  or XPRESS, several per WIM) read and match `wimlib-imagex apply` 1.14.4 on every file, and
  alternate data streams list as `file:stream` entries with `ArchiveEntry.streamOf`, checked
  against `ntfscat` on an NTFS image wimlib applied to. LZMS is written from wimlib's
  `lzms_decompress.c` (LGPL) as a description only; its Huffman construction is ported from
  wimlib's MIT `compress_common.c`. Reparse data waits for a place on the entry.
- Step 6, Quantum half, is done: Quantum folders with windows of 2^10 to 2^21 bytes decode as
  cabextract 1.11 does, streamed through the window, which counts against `maxDecoderMemory`. A
  test-only Quantum writer makes the fixtures; real cabinets from libmspack's suite (LGPL data,
  not checked in) match cabextract locally.
- Step 6 is done: cabinet sets read through `ArchiveOpenOptions.volumes` from any cabinet of the
  set (the previous and next names followed, at most `maxSegments`, at most 8 cabinets open).
  Folders continued across cabinets merge as libmspack's `cabd.c` (read as a description) merges
  them, and data blocks split between cabinets join with each piece's checksum checked. A
  test-only writer splits stored and MSZIP folders as makecab does; its sets, a 9 MB folder over
  1 MB cabinets, and real makecab sets from cabextract's and libmspack's suites (GPL and LGPL
  data, not checked in) match cabextract 1.11 from every starting cabinet. About 24,000 damaged
  sets raised nothing but `ArchiveException`.
- Step 7's split WIMs are done: `WimReader` reads `name.swm`, `name2.swm`, ... from the first
  part, checking each part's GUID, number and compression, with a lookup table per part. Split
  sets of uncompressed, XPRESS, LZX and LZMS WIMs with two images match `wimlib-imagex apply
  --ref` 1.14.4 on every file. wimlib cannot split solid WIMs, so that case has no fixture.
- Step 3 is done: `VolumeResolver` (with `name` and `volumeNamed` for CAB's next-cabinet field),
  `ConcatenatedSource` (at most 8 volumes open, sizes fixed when joined) and `SiblingVolumes` in
  `archivekodec-io`. 7z `.7z.001` sets and ZIP split (`zip -s`, ZIP64 included) and byte-split
  (`.zip.001`) archives match `7z x` and `unzip` file for file; about 9,000 damaged or
  incomplete sets raised nothing but `ArchiveException`. `ZipStreamReader` is not split-aware.
- Step 8 is done: zisofs v1 and v2 (zlib) match `xorriso -osirrox on -extract`, and UDF 1.02 to
  2.60 (FE and EFE, all allocation descriptor kinds, physical, sparable, VAT and metadata
  partitions) matches `7z x` on every image 7-Zip reads; VAT, sparable and metadata images with
  files come from a generator written to ECMA-167, since no installed tool populates them. About
  82,000 damaged images raised nothing but `ArchiveException`. Interleaved ISO files and UDF named
  streams remain.
- Step 10, first part, is done: `archivekodec-lzfse` (LZFSE and LZVN decode, ported from Apple's
  lzfse, exact on everything `lzfse -encode` wrote), `archivekodec-xar` (TOC parsed by a bounded
  XML reader; stored, gzip, bzip2, xz, LZMA and LZFSE data; SHA-1, SHA-256 and MD5 checks; exact
  against `bsdtar -x`) and `archivekodec-lha` (`-lh0-`, `-lh1-`, `-lh4-` to `-lh7-`, `-lhx-`,
  `-lk7-`, `-lzs-`, `-lz4-`, `-lz5-`, `-pm0-`, header levels 0 to 3, ported from lhasa; 192 of
  lhasa's 218 test archives match `lha x`, the rest refused by design or differing only in
  MacBinary wrapping). Left: LHA `-lh3-`.
- LHA `-pm1-` and `-pm2-` are done, ported from lhasa's `pm1_decoder.c` and `pm2_decoder.c`; every
  PMarc archive in lhasa's suite matches `lha x`. `-lh2-` is ported from compcol (MIT, written
  clean-room from a description); lhasa cannot read it, so UNLHA32's `lh2.lzh` is checked by its
  CRC-16 and text. `-lh3-` stays refused: no permissively licensed decoder or description of it
  was found (lhasa lacks it, compcol has only `-lh2-`).
- Step 9 is done: RAR4 and RAR5 volume sets through D1 (`name.partN.rar` and `name.rar`,
  `name.r00`, ... in `SiblingVolumes`), members split across volumes streamed across them with
  each part's CRC checked; RAR5 encryption of data and headers with the password check, from
  the technote; RAR 3.x encryption, RAR 1.5 and RAR 2.0 compression (with multimedia) ported
  from XADMaster. No RAR program is used: 151 members of third-party archives from libarchive,
  SharpCompress and rarfile (checked in where permissively licensed) match `unar` or `7z x`,
  and a test-only RAR 2.0 multimedia writer covers the audio blocks no archive has, which unar
  and 7-Zip both extract. About 15,000 damaged archives raised nothing but `ArchiveException`.
  Left: RAR 1.5 and 2.0 encryption, the RGB and Itanium filters on real archives (they run
  through the VM, but no fixture uses them), and RAR5 encrypted volume sets (no fixture).
- Step 10, second part, is done: `archivekodec-rpm` (header listing, gzip, bzip2, xz, LZMA, zstd
  and stored payloads through the cpio module's stream parser, stripped cpio, file and header
  digests; exact against `rpm2cpio | cpio -idm` on everything rpmbuild 4.18 writes, a 4 GiB file
  included) and `archivekodec-dmg` (UDIF chunks of every type, decoded one at a time; HFS+ and
  HFSX volumes with resource forks, hard links, extended attributes and `decmpfs` zlib, LZVN and
  LZFSE files; exact against `dmg2img` and `7z x` but where 7-Zip leaves hard links empty or
  cannot read LZFSE). No installed tool writes HFS+ files on Linux, so a test-only writer makes
  the volumes (`fsck.hfsplus` accepts them). About 84,000 damaged packages, images and volumes
  raised nothing but `ArchiveException`. Left: APFS, encrypted and sparse images, HFS journal
  replay, HFS (Mac OS Standard).
- Step 11, first pass (2026-12-18):
  - WIM symbolic links and junctions are listed as links with their targets, matching
    `wimlib-imagex apply` 1.14.4 (uncompressed, LZX and solid). Other reparse data stays unexposed.
  - Interleaved ISO 9660 files are read from their file units, and self-extracting LHA archives
    from the first header past the stub (opened as `lha`; not sniffed).
  - The conformance run found two more gaps, now closed: 7-Zip-zstd's 7z coder `04F71101`
    (read and written; bsdtar extracts what `SevenZipWriter` writes) and LHA's UTF-16 names
    (extended headers 0x44 and 0x45). `ARCHIVEKODEC_CONFORMANCE_RECORD=1`: 436 of 505 files
    match, up from 411; what differs is listed in `conformance/status.tsv` with its reason.
  - The JVM and klib ABI dumps cover everything since `1afeafd` (Apple targets inferred).
  - Size probes (`python3 size-probes/run.py --platforms js,wasm,native`) are within budget: the
    full probe grew by 1% (JS gzip 521,749 B, wasm 1,280,075 B, linuxX64 4,253,456 B). The JVM
    row needs the Android SDK and the baseline every platform, so neither was recorded again.
  - The Stage 3 table already has a row for each module this stage added.
- Awaiting the owner's decision on "Out of scope": the rest of `docs/formats.md`'s "Refused on
  read" list, each of which lacks a permissive reference, a fixture or tool to check against, or
  is a policy choice:
  - zisofs2 files compressed with anything but zlib (no tool writes them; the algorithm bytes
    and framing are unverified);
  - UDF named streams and extended attributes (no tool on Linux writes them);
  - RAR 1.5 and 2.0 encryption (whether the XADMaster permission covers its crypto handles),
    RAR 7 dictionaries over 4 GiB, RAR5 key derivations over 2^24 rounds (a time limit);
  - LHA `-lh3-` (no permissively licensed description or decoder);
  - XAR and RPM signature verification (RSA, X.509 and OpenPGP, and a trust policy), and
    checksum styles no tool writes (SHA-3 file digests);
  - DMG: APFS, encrypted images, sparse images and bundles, images before Mac OS X 10.2;
  - HFS+: journal replay, extended attributes in extents, `decmpfs` types beyond those read,
    directory hard links, and HFS (Mac OS Standard);
  - SquashFS extended attributes outside `user.`, `trusted.` and `security.`;
  - by design rather than gaps: CAB spans, split WIMs and RAR volumes without a
    `VolumeResolver`, ZIP masked headers and patched data (bit 13 and bit 5, alongside PKWARE
    strong encryption, already out of scope), MacBinary-wrapped LHA members, delta RPMs and
    `%ghost` files, RPM payload compressors beyond gzip, bzip2, xz, LZMA and zstd, and DMG
    sniffing of images that start with raw data.
- Left in step 11: the owner's decision above; then the stage closes.
- Earlier note, before step 11 began: step 11 (close). `docs/formats.md`'s "Refused on read" list still holds items that are
  not under the issue's "Out of scope": interleaved ISO files and zisofs2 with other
  compressors, UDF named streams and extended attributes, WIM reparse data, RAR 1.5 and 2.0
  encryption, LHA `-lh3-` (no permissive description found), XAR and RPM signatures and
  checksum styles, DMG's APFS, encrypted and sparse images, HFS+ journal replay and HFS (Mac OS
  Standard). Each is either done, or moved to "Out of scope" with the owner's agreement. Then:
  a row in the stage 3 module table for each module this stage added (lzfse, xar, lha, rpm,
  dmg), the size probes (`python3 size-probes/run.py`), and `ARCHIVEKODEC_CONFORMANCE_RECORD=1`
  for the conformance corpora.
