# Stage 2: bounded memory everywhere

Issue #154, Stage 2. **Done when:** every codec and every reader and writer has a small-heap
acceptance test on data larger than the heap.

## Where it is today (measured)

`SmallHeapCodecTest` (JVM) encodes 128 MiB through each codec's `EncoderSession` into a file and
decodes it from a `ByteSource` into a sink, each in a child JVM with a 40 MiB heap. When the
encoder does not stream, a large-heap child writes the file, so the decoder is judged on its own.

| Streams | Codecs |
|---|---|
| Both ways | bzip2, deflate, gzip, lz4, lzip, xz, zlib, zstd |
| Decoding only | compress, lzma, lzop |
| Neither | brotli, deflate64, lzma2, lzw, packbits, palmdoc, ppmd, snappy, snappy-framed |

The streaming contracts already exist in `base`: `ByteSource`, `ByteSink`, `EncoderSession`
(write, flush, finish), and `Decoder.decompress(source, sink, limits)`. Their defaults buffer the
whole input, which is why every codec "overrides" them by reflection and yet nine run out of heap.

For archives, TAR, cpio and ar read and write forward-only (`*StreamReader`, `*StreamWriter`,
`TarStreamSink`) and `ZipStreamWriter` writes ZIP entry by entry. `ArchiveReader.read(entry,
sink)` streams for ZIP's STORE and DEFLATE members; every other reader's default materializes the
entry first. There is no `RandomAccessSink`.

## Progress

- Steps 1 to 6 are done: every codec streams both ways in the 40 MiB heap, and raw snappy
  stays the permanent exception. `SmallHeapCodecTest.KNOWN` is the live list. The raw LZO1X
  codec, added in Stage 6, decodes in its 48 KiB window but its encoder holds the input: a
  literal run's length comes before its bytes, so input without matches is one run. lzop, which
  frames LZO1X in blocks, streams both ways.
- Step 7 is done: every reader's `read(entry, sink)` streams, and `ArchiveSmallHeapTest` reads a
  128 MiB entry of 21 rows in the 40 MiB heap; only `wim-lzms` stays known (LZMS is not
  implemented). `SinkReadParityTest` checks that the sink route writes what `read` returns for
  archives the reference tools write, wrong passwords included. Decisions made in step 7:
  - Integrity values computed over the output (CRC-32, cpio sums, WIM SHA-1) are checked at the
    end, after the data was written, as ZIP already did. WinZip AES instead checks its HMAC over
    the ciphertext in a first pass, so nothing is decrypted unless it matches; the HMAC is
    computed incrementally with the built-in SHA-1 whatever the crypto provider.
  - A cpio crc record's byte sum is checked over the stored bytes before the copy.
  - CAB streams a stored or MSZIP folder only above 8 MiB and when it is not cached: below that,
    decoding the folder whole and keeping it serves the files after it without decoding again.
  - 7z streams a folder that holds one file (the non-solid case) with one decoding coder, AES
    before it or not.
  - Moved to step 8: solid 7z folders and folders with filter chains (BCJ, delta), CAB LZX
    folders, and compressed RAR members (RAR5 applies filters to decoded ranges, and both
    unpackers address their input as one array). These still read whole before writing.
- Step 8 is done: 7z solid folders and filter chains, CAB LZX folders and compressed RAR members
  stream, `readEach` decodes a solid folder once (and `extract` runs on it), and
  `RandomAccessSink` is in `archive-api` with an in-memory sink and a JVM file sink in
  `archivekodec-io`. `ArchiveSmallHeapTest` gains `7z-bcj`, `7z-solid` (read by `readEach`),
  `cab-lzx` and `rar5-lzss`. Decisions made in step 8:
  - ARM Thumb streams too: its converter keeps the unexamined tail like the other branch
    filters, so no filter keeps the whole route.
  - Where no free tool writes the format, the tests carry a small writer of their own: an LZX
    cabinet writer (checked against cabextract) and a RAR5 compressor with delta, E8, E8E9 and
    ARM filters (checked against 7-Zip's RAR codec). They exist to reach a decoder's window and
    held-back filter output, not to compress well.
  - RAR 2.9 has no writer here; every fixture member streams with parity against the whole
    read, and the 241 MB PPMd fixture member streams in a 64 MiB heap (its model is 25 MiB).
    Building a replacement PPMd model, or a replacement unpacker, now lets the old one go first.
  - `extract` reads an entry that prompts for a password alone, after its prompt, since the
    prompt suspends and `readEach` calls back synchronously; runs of other entries go through
    `readEach`.
  - A CAB folder whose selected files overlap is read entry by entry; the decode-once pass needs
    ranges in order and apart.
- Decisions made on the way: the acceptance test decodes with `maxDecoderMemory` at 16 MiB, since
  raw LZMA2 names no dictionary and keeps that much history; the `.lzma` session uses a 4 MiB
  dictionary and an end marker; `LzOutput` grows by doubling, so a large window costs memory only
  as the output fills it.
- Step 9 is done: `open` reads a TAR or cpio archive inside a layer forward through a
  `LayeredReader`, and `InitramfsReader` reads compressed segments with a `CodecRegistry`.
  `ArchiveSmallHeapTest` gains `open-tar-gz`, `open-tar-xz`, `open-tar-zst` and `open-cpio-bz2`.
  Decisions made in step 9:
  - The detection pass collects at least 64 KiB even when the snapshot limit is lower, so the
    inner format can always be sniffed.
  - A listing failure is thrown by `open`, not by the first `entries()`, as with a snapshot.
  - GNU `cpio -H crc` writes a sum of 0 for symlinks. The layered listing does not fail on a
    sum mismatch; it refuses only reads of that hard-link group, as the random-access reader
    does when reading.
  - A cpio directory with a body is refused by the stream sink above 32 KiB, so the outcome does
    not depend on how the pushed pieces fall.
  - `MemberDecoder.decodeMember` takes a `ByteSource` and returns the bytes it consumed, since
    the decoders already read through `ByteSource`; the reader positions the next segment by it.
  - Mixed images are tested with the reference tools on the JVM and with the library's own
    encoders in common code, instead of a committed fixture.

- Step 10 is done; see "Step 10 in detail" for what the audit found and what stays open.
- Step 11 is done: `ZipStreamReader` reads the sequential profile, with parity against
  `ZipReader` for `ZipWriter`, `ZipStreamWriter`, `java.util.zip`, Info-ZIP `zip` (files and
  pipes, deflated and stored) and 7-Zip (bzip2, LZMA, Deflate64), and the `zip-stream` small-heap
  row. Decisions made in step 11:
  - Stored entries sized by a signed descriptor are read, not refused: the data ends at the
    first signature followed by the CRC-32 and sizes of the bytes before it, which no data
    holds by chance. An unsigned descriptor after stored data is still refused.
  - With bit 3, the local sizes count only when the compressed size is nonzero: Info-ZIP writing
    to a pipe fills in the uncompressed size alone.
  - 4- and 8-byte descriptor sizes are told apart by the values, since `ZipStreamWriter`, like
    `java.util.zip`, puts no ZIP64 extra in the local header.
  - `next()` skips an entry of known size without decoding it, so encrypted entries can be
    stepped over; reading one is refused.

## Design

### Codecs

Each codec that does not stream gets a decoder that holds only its window, block or model, and
an `EncoderSession` that holds only its window or block, behind the existing contracts. No new
public API: the default buffering paths are replaced codec by codec.

- **lzma2** decoding and encoding: the chunk loop that xz already streams, exposed raw.
- **deflate64**: the DEFLATE streaming inflater and deflater with the 64 KiB window and long
  matches.
- **lzw, packbits, compress, lzop** encoding: their table or block state is small; output goes to
  the sink as it is produced.
- **lzma** encoding: the encoder writes its range coder output through a sink and keeps a window
  of the dictionary size, not the input.
- **palmdoc**: 4,096-byte records, decoded and encoded one record at a time.
- **ppmd**: the model is bounded by its order and memory setting; decoding and encoding run the
  range coder over a source and sink.
- **brotli**: decoding keeps the ring buffer of the stream's window (at most 16 MiB); encoding
  emits one meta-block per window-sized chunk.
- **snappy-framed**: chunks of at most 64 KiB, independent, both ways.
- **snappy** (raw): the format puts the uncompressed length first and lets a copy reach back to
  the start of the output, so neither direction can be bounded. It is documented as whole-array
  only, and `SmallHeapCodecTest` lists it as a permanent exception with that reason.

### Readers and writers

- An `ArchiveSmallHeapTest` does for each format what the codec test does: write an archive
  holding one entry larger than the heap (with the streaming writer where one exists, a large-heap
  child otherwise), then read the entry into a sink in a small heap.
- Each reader's `read(entry, sink)` streams through the codec's streaming decoder over a bounded
  source window of the member's range, instead of materializing.
- Solid 7z and CAB folders stream across entries: a read of entry *k* decodes the folder from its
  start into a sink that discards until *k*'s offset, keeping no folder copy. A sequential
  `forEach` visits every entry in one pass.
- `RandomAccessSink` (write at an offset, size, close) for writers with forward pointers; ZIP's
  stream writer does not need it, the 7z and ISO writers of Stage 6 will.

### `open` and wrappers

`open` removes any compression layer (gzip, bzip2, xz, zstd, LZ4, framed Snappy) through the
installed wrapper descriptors with a streaming decoder: a TAR inside reads forward-only; a format
that needs random access gets a decoded spool bounded by `maxUncompressedBytes`.

## Step 7 in detail: the archive acceptance test

`ArchiveSmallHeapTest` (JVM, opt-in with `ARCHIVEKODEC_SMALL_HEAP=1`, run by the same CI job as
the codec test) has one row per format and method. For each row the parent writes a 128 MiB
input file, builds an archive holding it as one entry, and computes the input's CRC-32. A child
JVM with a 40 MiB heap opens the archive through a file-backed `RandomAccessSource`, finds the
entry, reads it with `read(entry, sink, limits)` into a CRC-32 sink, and prints the CRC. Limits:
the default output limits, `maxDecoderMemory` 16 MiB, as in the codec test.

Archives come from this library's streaming writers where they exist (TAR, cpio, ar, ZIP), and
otherwise from reference tools the CI job installs from apt: `7z` (7z, and ZIP methods this
library does not write: LZMA, PPMd, AES, ZipCrypto), `xorriso` (ISO 9660), `mksquashfs`,
`wimcapture` and `gcab` (MSZIP CAB). Tool options keep dictionaries within 16 MiB. A row whose
tool is missing is skipped locally and fails in CI, where `ARCHIVEKODEC_SMALL_HEAP_TOOLS=1` says
the tools must be there.

Rows that fail are a ratchet (`KNOWN`, with reasons), like the codec test. RAR has no writer
and no free tool that writes it; its row reads a stored RAR5 archive that the test assembles
itself (signature, main header, one file header, the data, the end header, each with its CRC).

The read side, by reader:

- **TAR, ar, cpio, ISO 9660**: the entry is one or more stored ranges. `read(entry, sink)` copies
  each range in 1 MiB pieces after the same checks the array read makes (cpio's checksums run
  over the pieces as they pass). TAR's sparse maps write zeros for holes in pieces.
- **ZIP**: already streams most methods. Added: members sized by a data descriptor (the
  central directory has the sizes), LZMA and PPMd through their method bindings over a source,
  and ZipCrypto and WinZip AES, whose ciphers run over the source in pieces (AES's HMAC is
  checked at the end, as the CRC-32 is).
- **SquashFS**: a file is a list of independently compressed blocks plus an optional fragment:
  each block is decoded and written in turn.
- **WIM**: a resource is a chunk table and independently compressed chunks: each chunk in turn.
- **7z, CAB**: a non-solid folder streams its coder chain from the packed range to the sink.
  Solid folders, where an entry is a slice of the folder's output, are step 8.
- **RAR**: the stored method copies ranges; compressed methods keep their window (up to the
  header's dictionary size, within `maxDecoderMemory`) and write as they decode.

## Step 8 in detail: solid folders, filters, LZX, RAR, `RandomAccessSink`

Step 7 left four readers that hold a whole folder or member before writing. Step 8 makes them
stream, and adds the one-pass visit the solid formats need to stay linear.

**One pass over many entries.** Streaming a solid folder per entry decodes the folder prefix
again for every entry: quadratic for an extraction loop. A new `ArchiveReader.readEach(entries,
limits, open)` reads the listed `entries` in archive order, calling `open(entry)` for the sink of
each (null skips the entry). The default reads each entry with `read(entry, sink, limits)`. 7z
overrides it to decode each folder once, routing every file's range to its sink; CAB does the
same for its folders. `extract` in `archivekodec-io` moves onto it, so extracting a solid archive
decodes each folder once with memory bounded by the decoder's window.

**7z.** `streamFolder` generalises from one coder to a chain: the packed stream, AES if present,
one decoder, then output filters applied as sink wrappers. Delta keeps 256 bytes of history. The
branch filters with aligned instructions (x86 via a stateful converter that holds back its last
four bytes, PowerPC, SPARC, ARM, ARM64, IA-64) run over pieces whose length is a multiple of the
alignment, with the stream position as the start. ARM Thumb, whose 4-byte calls sit on 2-byte
boundaries, keeps the whole route. Solid folders stream per entry (decode to the entry's range,
discard before) when read alone, and once per folder through `readEach`.

**CAB LZX.** `Lzx` decodes frame by frame from a byte source into its window and writes each
frame, after the E8 translation that applies to the first 32768 frames, to the sink. The CAB
reader feeds it the folder's data blocks as one stream, checking each block's checksum as it
is read.

**RAR.** Both unpackers take their input from a `SourceBuffer` over the member's packed range and
write decoded bytes from their window to a sink. RAR5 filters (delta, E8, E8E9, ARM) apply to a
range of output that ends at most a filter block (4 MiB) past the write position: output is held
back until every filter that covers it has run, so memory is the window plus one filter block.
RAR 2.9 VM filters work the same way on its 4 MiB window. Solid members keep the unpacker across
reads as today.

**`RandomAccessSink`** joins `archive-api`: `write(offset, bytes, from, length)`, `size`,
`close`, with an in-memory implementation and a JVM file one in `archivekodec-io`, ready for the
Stage 6 writers that patch forward pointers (7z, ISO).

**Tests.** `ArchiveSmallHeapTest` gains `7z-solid` (several files with the 128 MiB one last, read
by `readEach`) and `7z-bcj`. LZX and compressed RAR have no free writer for a 128 MiB archive;
their streaming is covered by `SinkReadParityTest` over the existing fixtures and a JVM test that
bounds allocation while reading the largest fixture member. `readEach` gets a contract test over
every reader: it writes what `read` returns for each entry, in archive order, and skips entries
whose sink is null.

Order: `readEach` and the 7z chain first (the small-heap rows), then LZX, then RAR, then
`RandomAccessSink`.

## Step 9 in detail: `open` through a compression layer, and initramfs segments

**Where it is.** `open` already removes every layer the registry installs (gzip, bzip2, xz, lzip,
Unix compress, lzop, zstd, LZ4, framed Snappy), but it decodes the layer whole into an array and
opens the inner archive over that snapshot; `open(source)` also reads the whole compressed source
into memory first. `InitramfsReader` refuses compressed segments. Decoders are push-only
(`decompress(source, sink)`), and common code has no threads, so an inner reader cannot pull
decoded bytes: whatever reads the inner archive must be fed by the decoder's sink.

**Detection pass.** `open` decodes the layer, streaming its input from the source, into a capped
collector (8 MiB, the CAB folder threshold). If the stream ends inside the cap, the collected
bytes are the snapshot and everything happens exactly as today. Otherwise the decode is stopped
(a private `Throwable` that no decoder catches) and the inner format is sniffed from the head:

- **TAR** opens as a layered reader fed by `TarStreamSink`.
- **cpio** opens as a layered reader fed by a new `CpioStreamSink`.
- **Anything else** (ZIP, 7z, ISO, ar, ...) needs random access, or a name table that may be
  large (ar), so it is decoded whole as today, under `maxUncompressedBytes`. This is the documented
  exception; decompress such a layer to a file first to read it in bounded memory.

**Layered reader.** It owns the compressed source and re-decodes from the start for each pass,
with memory near the decoder's window and one header:

- `entries()`: one pass through the stream sink, discarding data; the listing is cached.
- `read(entry, sink)`: a pass that forwards the entry's data and stops right after it.
- `read(entry)`: the same into an array, under the read's limits.
- `readEach`: one pass for all the wanted entries, in archive order.

Hard links read their target's data as the random-access readers do. For TAR, that is the last
earlier member with the link's name. For cpio, it is the group's last nonempty payload within
the segment, which the listing pass records from the device and inode key the stream sink
exposes (an internal accessor). When the forward parser refuses a feature that the random-access
reader accepts (TAR sparse members), `open` falls back to decoding whole, so no archive that opens
today stops opening.

Offsets in parser errors are decoded-stream offsets and in decoder errors compressed ones, as
today. `entries()` of the layered reader equals the snapshot reader's for the same archive: a
parity test forces the layered route with an internal threshold of zero.

**`CpioStreamSink`** is the push-side partner of `CpioStreamReader`, as `TarStreamSink` is for
TAR. Rather than a second parser, it drives a `CpioStreamReader` over a queue of pushed bytes and
calls the reader only when the queue holds enough for the step: one header (128 KiB covers the
110-byte header, a 64 KiB name and padding), or the bytes of data it asks for. At `finish` the
queue is drained to the end. The reader thus never sees a short read that is not the real end,
memory stays near one header plus one pushed piece, and the sink inherits every check of the
reader. ar gets no sink: its GNU name table may be 16 MiB, which would set the lookahead.

**Initramfs.** The kernel's initramfs is a sequence of segments, each either plain newc/crc
records or one compressed stream holding them (gzip, bzip2, LZMA, xz, lzop, LZ4 legacy, zstd),
with zero padding between. `InitramfsReader` takes an optional `CodecRegistry`; with one, a
segment that starts with a compression magic is listed by decoding exactly one stream into a
`CpioStreamSink`, and listing resumes after the stream's last byte. Reading an entry of a
compressed segment decodes that segment again up to the entry. Without a registry, or for a codec
it lacks, the reader refuses as today. Finding where a stream ends needs decoders that stop after
one stream and report what they consumed, so an internal `MemberDecoder` interface in `base`
(decode one stream from a `SourceBuffer`, leaving it positioned after the stream) is implemented
by the built-in gzip, bzip2, LZMA, xz, lzop, LZ4 and zstd decoders. An LZ4 legacy stream has no
end marker; it ends where the next 4 bytes are not a valid block size (zero padding, a cpio
header or another magic), as in the kernel.

**Tests.**

- `ArchiveSmallHeapTest` gains rows that go through `ArchiveKodec.open` on a source:
  - `open-tar-gz`, `open-tar-xz` and `open-tar-zst`, each with a 128 MiB member, read by
    `read(entry, sink)`;
  - `open-cpio-bz2`.
- A parity test reads TAR and cpio fixtures through the layered route and the snapshot route,
  comparing listings and every entry's data: hard links, a cpio hard-link group, empty files and
  long names.
- The sparse fallback has its own test.
- Initramfs tests build mixed images with the reference tools (`cpio`, `gzip`, `xz --check=crc32`,
  `zstd`, `lz4 -l`) and compare the reader's listing and data with what the tools put in. A
  committed fixture covers targets without the tools.

**Order.**

1. `CpioStreamSink`.
2. The layered reader and the detection pass in `open`.
3. `MemberDecoder` and the initramfs segments.

## Step 10 in detail: encoder memory and 64-bit sizes

**Encoder memory.** An audit of every encoder found the match structures already bounded: the
zstd, LZMA and brotli encoders keep chains of `ringSize(window)` and DEFLATE a window-sized
`prev`, so no encoder allocates an array of the input's size beyond the input and output
themselves. The one leftover was the xz writer copying its whole output to checksum the index;
the index is now built apart (a few bytes) and appended.

**64-bit sizes.** An audit of every writer and every `read(entry, sink)` path, with the fixes:

- 7z refused to list a folder whose files pass 2 GiB of output, though the streaming read keeps
  64-bit offsets. The listing no longer checks; a folder that does not stream (BCJ2, several
  packed streams) and is above 2 GiB is refused when it would be decoded whole.
- The WinZip AES counter was 32 bits and would wrap after 64 GiB of an entry, decrypting wrong
  data silently (AE-2 has no CRC). It is 64 bits on both the built-in and provider paths.
- `ZipStreamWriter` wrote a 4-byte data descriptor for an entry of exactly 0xFFFFFFFF bytes while
  its central record used ZIP64; both now switch at 0xFFFFFFFF, as Go and Java do.
- `CpioStreamWriter` capped odc sizes at 4 GiB; odc holds 11 octal digits (8 GiB).
- `TarStreamWriter` wrote a time outside the 11 octal digits of ustar truncated; it now adds a
  pax `mtime` record, as it does `size` above 8 GiB.

`LargeEntryTest` writes TAR (9 GiB, pax size), ZIP64 (5 GiB and exactly 0xFFFFFFFF), cpio odc
(5 GiB) and newc (3 GiB), ar (5 GiB) with the streaming writers, and a hand-built stored 7z
folder of two 1.5 GiB files, then reads each into a sink by the random-access reader and, where
one exists, the forward reader. The data is zeros, kept as holes, so it runs in memory.

**Flush.** The issue asks for sync and full flush on DEFLATE and zlib, and frame or block
flush on zstd, LZ4, xz and brotli. Every streaming session already had `flush()`, but brotli's
wrote only full meta-blocks; it now ends the meta-block and pads to a byte with an empty metadata
block. `EncoderSession.fullFlush()` is new: DEFLATE sessions drop their history after a sync
flush, and the sessions whose frames or blocks are independent make it their `flush()`.
`StreamingCodecTest` checks that each flushed prefix, plus the format's shortest ending, decodes
to what was written, and that raw DEFLATE, zstd and LZ4 output after a full flush stands alone.

**What stays open, documented.** The whole-array writers (`ZipWriter`, `TarWriter`,
`CpioWriter`, `ArWriter`) take `ByteArray` entries and are bounded at 2 GiB by design; the
streaming writers are the large-data route, and encrypted ZIP writing is whole-array only. Three
read paths decode an entry whole and are refused above an array: a ZIP member whose central
record carries no sizes (bit 3 with zeros, which only broken writers produce), a 7z folder that
does not stream (BCJ2), and `open` through a layer whose inner format is not TAR or cpio (step
9). `maxUncompressedBytes` defaults to 2 GiB, so a read above it is a limit to raise, not a cap.

## Step 11 in detail: ZIP forward-only, the sequential profile

**Where it is.** TAR, cpio and ar read forward from a `ByteSource`; ZIP needs a seekable
source, since `ZipReader` starts from the central directory at the end. The issue asks for a
documented sequential profile with its known limits, or bounded spooling. Spooling a ZIP
bounded by memory is not possible in general (the directory is at the end), so this is the
profile.

**`ZipStreamReader(source, nameDecoder, limits, codecs)`** in the core's `zip` package, shaped
like `TarStreamReader`: `next()` returns the entry of the next local header, or null at the
central directory or end record; `read(sink, limits)` streams the current entry's data; `next()`
skips what was not read; fail-stop as the other stream readers. The whole input goes through one
`SourceBuffer`, so a decoder that stops at its stream's end leaves the buffer exactly after it.

- **Sizes in the local header** (bit 3 clear, or ZIP64 extra 0x0001 for 0xFFFFFFFF fields): the
  data is a bounded view of `compressedSize` bytes, decoded by any decoder the registry binds to
  the method (stored, DEFLATE, Deflate64, bzip2, LZMA, zstd, xz, ...); the CRC-32 and size are
  checked at the end.
- **Sizes in a data descriptor** (bit 3 set, as streaming writers produce): DEFLATE and Deflate64
  find their own end, so the inflater runs on the shared buffer and the descriptor follows it,
  with or without its signature, with 8-byte sizes when the local header carries a ZIP64 extra.
  The descriptor's CRC-32 and both sizes must match what was read.
- **Entry metadata** from the local header: the name (UTF-8 flag, Unicode Path extra 0x7075,
  else the name decoder, CP437 by default), DOS and extended times, ids (0x7875), method, CRC-32
  and sizes when known (`size` is -1 until a descriptor entry is read).

**The profile's limits, refused with `ArchiveUnsupportedException` or documented:**

- A stored entry, or one of another method that does not find its own end, sized only by a data
  descriptor: there is no way to find where it ends without guessing at a signature.
- Encrypted entries (ZipCrypto, WinZip AES, strong encryption): AES checks its authentication
  code before decrypting, which needs the data twice.
- Only the central directory holds Unix modes, Windows attributes and comments, so entries lack
  them; and the directory decides what the archive holds, so a local record it omits (an
  appended or replaced entry) is listed here and not by `ZipReader`.
- A prefix before the first local header (self-extracting archives) and split archives are
  refused as a damaged header.

**Tests.** A parity test reads archives written by `ZipWriter`, `ZipStreamWriter` (descriptors),
Java's `ZipOutputStream` (descriptors, and stored entries with sizes), and Info-ZIP `zip` and 7-Zip
where present (bzip2, LZMA, ZIP64), through both readers, comparing names, sizes, times and data.
Refusals and corruptions: stored with a descriptor, encrypted, an unknown method, a CRC-32 or
size mismatch, a truncated entry. `LargeEntryTest` reads its 5 GiB ZIP64 entry forward, and
`ArchiveSmallHeapTest` gains `zip-stream`, a 128 MiB DEFLATE entry read forward in 40 MiB.

**Order.** Local header parsing and the known-size path; the descriptor path; tests; docs.

## Plan

1. **Acceptance test for codecs** with the gaps as a ratchet (this document's table). Done first,
   so every later commit shows its effect.
2. **lzma2, deflate64**: reuse of existing streaming engines.
3. **lzw, packbits, compress, lzop, lzma** encoders; **lzw, packbits** decoders.
4. **palmdoc, snappy-framed** both ways.
5. **ppmd** both ways.
6. **brotli** both ways.
7. **Archive acceptance test** with gaps as a ratchet; each reader's `read(entry, sink)` streams.
8. **Solid folders** (7z, CAB) stream; 7z filter chains, CAB LZX and compressed RAR stream;
   `RandomAccessSink`.
9. **`open` removes every compression layer** with bounded memory; initramfs segments. See
   "Step 9 in detail".
10. **Encoder memory** and **64-bit sizes** checks that the earlier steps leave open. See
    "Step 10 in detail".
11. **ZIP forward-only**, the sequential profile. See "Step 11 in detail".
