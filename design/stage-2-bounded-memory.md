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
  stays the permanent exception. `SmallHeapCodecTest.KNOWN` is the live list.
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
- Decisions made on the way: the acceptance test decodes with `maxDecoderMemory` at 16 MiB, since
  raw LZMA2 names no dictionary and keeps that much history; the `.lzma` session uses a 4 MiB
  dictionary and an end marker; `LzOutput` grows by doubling, so a large window costs memory only
  as the output fills it.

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
9. **`open` removes every compression layer** with bounded memory; initramfs segments.
10. **Encoder memory** and **64-bit sizes** checks that the earlier steps leave open.
