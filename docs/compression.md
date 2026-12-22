# Compression

Every codec takes a whole `ByteArray` and returns one, with the same calls on every target.
The codecs hang off the `ArchiveKodec` object, and the same instances are fields of `Codecs`.

```kotlin
val gz = Codecs.GZIP.compress(bytes)       // a gzip member
val z = Codecs.ZLIB.compress(bytes)        // a zlib stream, as in PNG IDAT and PDF FlateDecode
val raw = Codecs.DEFLATE.compress(bytes)   // bare RFC 1951
val back = Codecs.GZIP.decompress(gz)
```

All 18 accessors are non-null: `store`, `deflate`, `deflate64`, `bzip2`, `lzma`, `lzma2`,
`xz`, `zstd`, `brotli`, `ppmd`, `gzip`, `zlib`, `lz4`, `snappy`, `snappyFramed`, `lzw`,
`packBits` and `palmDoc`.
[Format support](formats.md#codecs) lists what each one decodes and encodes.

## Find a codec by name

```kotlin
Codecs.byName("lz4")                  // the same instance as Codecs.LZ4
Codecs.byFormat(ArchiveFormat.GZIP)     // the same instance as Codecs.GZIP
```

A lookup by id, format or name ignores case and returns `null` when no codec matches.
Names are codec ids and not HTTP aliases, so `deflate` means raw DEFLATE and `zlib` means
the RFC 1950 wrapper.

`CodecId` is an open value: `CodecId("zstd") == CodecId.ZSTD`. Its name is lowercase ASCII.
To ask whether a codec exists, compare `Codecs.REGISTRY.byId(id)` with `null`, or read
the registry's `implemented` list.

## Detect the format

`ArchiveKodec.decompress(bytes)` sniffs the first bytes and decodes gzip, zlib, bzip2, xz,
zstd, LZ4 or framed Snappy:

```kotlin
val detected = ArchiveKodec.decompress(compressedBytes)
```

It decodes one layer and keeps each codec's rules for concatenated members and checksums. An
archive, an unknown stream or a stream with no decoder throws `ArchiveUnsupportedException`
that names the detected format. Raw DEFLATE, raw Snappy, LZMA and brotli have no reliable
signature, so they need an explicit codec.

## Encoder options

`DeflateOptions` sets the level (0 to 12, default 6), the strategy, the window bits, a
preset dictionary and `iterations`. Levels 1 to 9 follow zlib; 10 to 12 are libdeflate's
near-optimal parser and give the same bytes as `libdeflate-gzip -10` to `-12`; `iterations`
above 0 runs Zopfli with that many iterations, the same bytes as `zopfli --iN` (15 is Zopfli's
default, and far slower than level 12). Levels above 9 and Zopfli take the
default strategy only and never use the platform deflater; their sessions encode chunks of
300,000 bytes (1,000,000 for Zopfli) with the previous 32 KiB as history. `Deflate.encode`,
`Zlib.compress`, `Gzip.compress` and the `options` of an `EntrySpec` in a ZIP take it. `Lz4Options` sets the block size, the
checksums, the content size, linked blocks and the level for `Lz4.frameCompress`: 1 (the
default) and 2 are the fast parser of `lz4 -1`, 3 to 9 LZ4HC's hash chain and 10 to 12 its
optimal parser, each within 1% of `lz4 -N` on the Canterbury Corpus. `dictionary` is
`lz4 -D`: an `Lz4Dictionary.of(bytes, id)`, of which LZ4 keeps the last 64 KiB. Independent
blocks each start from it; linked blocks see it before the first. With an `id` the frame names
it (FLG.DictID), which the lz4 tool ignores. Output is within 1% of `lz4 -N -D`, and
`lz4 -d -D` reads it. `Lz4.blockCompress` and `blockDecompress` take one too. `LzmaOptions` sets the
preset of the LZMA, LZMA2, xz and lzip encoders, `level` 0 to 9 and `extreme`, numbered as
xz's (and, for lzip, as lzip's): levels 0 to 3 use a hash chain and xz's fast parser, 4 to 9 a
binary tree and the optimal parser, each within 1% of `xz -N` and `lzip -N` on the Canterbury
Corpus. Without options `compress` uses level 6, as `xz` and `lzip` do, and needs 8 bytes of
memory per byte of its dictionary to encode; a streaming session without options uses level 3,
which keeps it near 20 MiB. Levels 7, 8 and 9 use 16, 32 and 64 MiB dictionaries and so need
about 170, 330 and 600 MiB to encode, as `xz -7` to `xz -9` do: more than the 256 to 512 MiB
heap an Android app usually gets, so pick level 6 or lower there.
For xz, `filters` applies up to three
`XzFilter`s before LZMA2, as `xz --x86 --lzma2` does: `Delta(distance)` and `Branch` for x86,
PowerPC, IA-64, ARM, ARM-Thumb, SPARC and ARM64, with an optional start offset; `blockSize`
cuts the input into blocks that decode on their own, as `xz --block-size`. On x86-64 programs
`--x86` at level 6 comes within 0.2% of `xz --x86 -6`. The other LZMA codecs reject both.
`ZstdOptions` sets zstd's `level`, -7 to 22 (the negative levels are `zstd --fast=N`): each
picks its strategy, window and tables from the input's size as `zstd -N` does, from a hash
table up to a binary tree with an optimal parser, and is within 1% of `zstd -N` on the
Canterbury Corpus. The default is level 3. The window stays within 8 MiB, so levels 20 to 22
match 19 for inputs up to that size. `longDistance = true` is `zstd --long`: a 128 MiB window
and zstd 1.5.5's long-distance matcher, within 0.6% of `zstd --long -N` on the Silesia corpus
at levels 1, 3, 9 and 19 (smaller at 1 to 9, since it follows zstd's single-thread path). Its
frames declare the 128 MiB window, which `zstd -d` accepts by default; our decoder needs
`maxDecoderMemory` of at least that, as its default of 256 MiB is.
`dictionary` is `zstd -D`: a `ZstdDictionary` read with `ZstdDictionary.of(bytes)` (a dictionary
from `zstd --train`, or raw content, which frames may refer back to) or trained with
`ZstdDictionary.train(samples, capacity)`. Its frames name the dictionary's ID and `zstd -d -D`
reads them; read them with `ZstdCodecs.decoder(dictionary, ...)`, which uses the dictionary each
frame names, or the first for frames that name none. Each level picks zstd's parameters for
compressing with a dictionary; on 160 to 479 small files of five kinds, with dictionaries zstd
trained at 16 KiB and 110 KiB, totals at levels 1, 3, 9 and 19 range from 2.7% smaller to 0.06%
larger than `zstd -N -D`. `train` is `zstd --train --maxdict=capacity`: zstd's FastCover with the
command-line tool's defaults, which picks the same content as zstd given the samples in the order
zstd loads them, unless two segment sizes compress within a hair of each other; its entropy
tables come from this encoder's statistics, and its dictionaries compress within 0.5% of zstd's.
A dictionary's content counts towards `maxDecoderMemory`.
`PpmdOptions` sets 7-Zip's PPMd `level`, 1 to 9: for ZIP's PPMd, order 3 + N with 2^(N - 1)
MiB of model memory, cutting off old contexts from level 7; `order`, `memoryMiB` and `restore`
override the level. Like 7-Zip it shrinks the memory for inputs under a sixteenth of it, and each
level writes the same number of bytes as `7z a -tzip -mm=PPMd -mx=N` on the Canterbury Corpus.
`restore = PpmdRestore.FREEZE` is ZIP's restore method 2: when memory runs out the model stops
growing and keeps its contexts. 7-Zip's builds neither write nor read it; ArchiveKodec's output
equals 7-Zip's C code built with `PPMD8_FREEZE_SUPPORT`.
`BrotliOptions` sets brotli's `quality`, 0 to 11, and `window`, the window bits from 10 to 24.
Each quality is a port of brotli 1.1.0's: `compress` gives the same bytes as `brotli -q N` on a
file, the window shrunk to the input as the tool does unless `window` is set, and a session the
same bytes as `brotli -q N -w 22` on a pipe, however the input is split into writes. Quality 0
and 1 compress fragments with a hash table, 2 to 9 use hash chains, the static dictionary and,
from 5, literal context modeling, and 10 and 11 a binary tree with a shortest-path parser and
the reference's block splitting and histogram clustering. Without options `compress` uses
quality 11, brotli's own default, and a session quality 1, since one at 11 holds about 128 MiB;
`archivekodec-brotli` alone encodes only 0 and 1 and uses 1. A session at window 22 holds an 8 MiB ring buffer and
the quality's match finder, up to 32 MiB at quality 9 and 32 MiB more (8 bytes per window byte)
at 10 and 11; quality 11 encodes about 2.3 times slower than the C tool on the JVM.
`largeWindow = true` is `brotli --large_window=N`: `window` may be 10 to 30, and from quality 3
the output is the tool's, byte for byte; qualities 0 to 2 ignore it, as brotli does. Such
streams are not RFC 7932: browsers and `Codecs.BROTLI` refuse them, while
`BrotliCodecs.decoder(largeWindow = true)` and `brotli -d` read them. Streamed, the window counts as
decoder memory. Window 30 takes a little under 2 GiB of input, and under 1 GiB at qualities 10
and 11.
Qualities 2 to 11 live in `archivekodec-brotli-encoder`, which the core depends on, so
`Codecs.BROTLI` has them all. A consumer of `archivekodec-brotli` alone gets the decoder and
qualities 0 and 1 (`BrotliCodecs.BROTLI`, the same bytes as the core's at those qualities);
asking it for 2 or more throws `IllegalArgumentException` naming the add-on, whose
`BrotliEncoderCodecs.BROTLI` takes every quality.

```kotlin
val small = Codecs.XZ.compress(bytes, LzmaOptions { level = 9 })
val program = Codecs.XZ.compress(executable, LzmaOptions { filters = listOf(XzFilter.Branch(BranchArchitecture.X86)) })
val smaller = Codecs.ZSTD.compress(bytes, ZstdOptions { level = 19 })
val modelled = Codecs.PPMD.compress(bytes, PpmdOptions { level = 9 })
val web = Codecs.BROTLI.compress(bytes, BrotliOptions { quality = 11 })
```

```kotlin
val fast = Deflate.encode(bytes, DeflateOptions { level = 1 })
val smallest = Gzip.compress(bytes, GzipHeader.DEFAULT, DeflateOptions { iterations = 15 })
val primed = Zlib.compress(bytes, DeflateOptions { dictionary = sharedDictionary })
val unprimed = Zlib.decompress(primed, ArchiveLimits.DEFAULT, sharedDictionary)
val frame = Lz4.frameCompress(bytes, Lz4Options { blockSize = Lz4BlockSize.KB_64; contentChecksum = true })
```

`Codec.compress(data, options)` takes the options class of that codec and throws
`IllegalArgumentException` for any other. The DEFLATE levels follow zlib's table, and the
output is within a few bytes of zlib's at the same level.

`LevelOptions(level)` asks any encoder for a level by the reference tool's numbering, so a loop
over a registry needs no options class per codec. `Encoder.levels` is the range an encoder takes
(0 to 12 for DEFLATE, zlib and gzip, 0 to 9 for LZMA, LZMA2, xz and lzip, 1 to 9 for bzip2, 1 to 12 for LZ4,
-7 to 22 for zstd, 1 to 9 for PPMd, 0 to 11 for brotli) or null for one without levels, which
rejects `LevelOptions`; a level outside the range throws `IllegalArgumentException`.
`LevelOptions(9)` gives the same bytes as `DeflateOptions { level = 9 }`.

```kotlin
for (id in Codecs.implemented) {
    val encoder = Codecs.REGISTRY.encoder(id) ?: continue
    val levels = encoder.levels ?: continue
    val smallest = encoder.compress(bytes, LevelOptions(levels.last))
}
```

An encoder gives the same bytes for the same input and options on every platform: a common test
holds a CRC-64 of each encoder's output at each level and runs on each one. A change to an
encoder can still change its output from one release to the next.

## Decoder settings

Most data decodes without settings: `Codecs.XZ.decompress(data)`. Some codecs leave a setting out
of their data, so the decoder must get it. The object of that codec's module then has a function
named `decoder`. It returns a `Decoder`, which works everywhere a codec does: on arrays, streams
and, through `CodecRegistry.withDecoder`, in archives.

| Data | Decoder | Setting |
|---|---|---|
| zstd with a dictionary | `ZstdCodecs.decoder(dictionary, ...)` | The dictionaries. Each frame names the one it needs |
| LZ4 with a dictionary | `FastCodecs.decoder(dictionary, ...)` | The dictionaries. Each frame names the one it needs |
| zlib with a preset dictionary | `FlateCodecs.decoder(dictionary)` | The dictionary's bytes |
| DEFLATE with a preset dictionary | `FlateCodecs.decoder(dictionary, CodecId.DEFLATE)` | The dictionary's bytes |
| brotli with a large window | `BrotliCodecs.decoder(largeWindow = true)` | Whether to accept large windows |
| LZX with a window below 2 MiB | `CabWimCodecs.decoder(LzxOptions { windowBits = 16 })` | The options that encoded the data |
| LZW of GIF or old TIFF files | `DocumentCodecs.decoder(LzwOptions.gif(8))` | The options that encoded the data |
| PDF's `RunLengthDecode` | `DocumentCodecs.decoder(PackBitsOptions.PDF_RUN_LENGTH)` | The options that encoded the data |

```kotlin
val dictionary = ZstdDictionary.of(dictionaryFile)
val packed = Codecs.ZSTD.compress(message, ZstdOptions { this.dictionary = dictionary })
val message = ZstdCodecs.decoder(dictionary).decompress(packed)
```

## Stream the output

A decode into a `ByteSink` writes the output in chunks instead of returning one array. A codec
keeps its window or block and no more, so the output can be larger than memory. The table under
[Memory](#memory) gives the figure for each codec.

```kotlin
val written: Long = Codecs.GZIP.decompress(gzBytes, ByteSink { chunk, offset, length ->
    out.write(chunk, offset, length)
}, ArchiveLimits { maxUncompressedBytes = 64L shl 30 })
```

The limits apply before every write, so raise `maxUncompressedBytes` for an output above its
16 GiB default. `archivekodec-io` adds the same call for kotlinx-io sources and sinks, as
[Files and extraction](files.md#kotlinx-io-adapters) shows.

## Stream both sides

A `ByteSource` is the input side of a `ByteSink`: decoders pull compressed bytes from it as
they need them. With a source and a sink, DEFLATE, zlib, gzip, bzip2, xz and zstd hold neither the input nor
the output whole, so both can be larger than memory. The ratio limit counts the compressed
bytes read so far.

```kotlin
val input = FileInputStream(path)
Codecs.GZIP.decompress(ByteSource { b, offset, length -> input.read(b, offset, length) },
    ByteSink { b, offset, length -> out.write(b, offset, length) }, limits)
```

To compress a stream, open an `EncoderSession` with `codec.encoder(sink)`, `write` the input
in pieces of any size and `finish` it. DEFLATE, zlib and gzip encode 1 MiB at a time, each
piece primed with the 32 KiB before it, so matches still reach back across pieces and the
output is a little larger than a whole-array encode. `flush` makes everything written so far
decodable from what the sink has, as zlib's sync flush does. bzip2 writes each full block as
its own stream, which every bzip2 decoder joins. zstd, LZMA2, xz and lzip write one frame, block or
member for all input, with matches over the whole window, so the output is within 1% of a
whole-array encode; `fullFlush` ends the frame, block or member early. LZ4 writes each 4 MiB of
input as a complete frame, which its decoders join. The xz, zstd, lzip and `.lzma`
decoders keep a window of the dictionary or the frame's window, which `maxDecoderMemory` bounds, and
the LZ4 decoder keeps two blocks, each at most 4 MiB in a standard frame and 8 MiB in a legacy
frame, and 128 KiB of history; Unix compress needs only
its code table and lzop one block. The other codecs keep the input and compress
it at `finish`, until they stream too.

```kotlin
val gzip = Codecs.GZIP.encoder(ByteSink { b, offset, length -> out.write(b, offset, length) })
for (chunk in chunks) gzip.write(chunk)
gzip.finish()
```

`codec.source(input, limits)` turns the decode around: it returns a `ByteSource` of the decoded
bytes, for a parser that asks for them. DEFLATE, Deflate64, zlib, gzip, bzip2, zstd, LZ4, LZMA, LZMA2,
xz, lzip, lzop and Unix compress decode one step at a time as the parser reads. The other codecs
decode the whole stream on the first read. Closing the result closes the input.

```kotlin
TarStreamReader(Codecs.GZIP.source(fileSource, limits)).let { tar ->
    while (true) {
        val entry = tar.next() ?: break
        if (entry.name == "manifest.json") return tar.read()
    }
}
```

`TarStreamWriter` writes a TAR entry by entry from sources, `TarStreamReader` reads one
forward from a source, and `TarStreamSink` reads one from bytes pushed into it, such as a
decoder's output, so a `.tar.gz` of any size goes through a fixed amount of memory in either
direction. Tests write and read a `.tar.gz`, a `.tar.bz2` and a `.tar.xz` larger than a 32 MiB JVM heap
through that heap.

```kotlin
val tar = TarStreamSink(object : TarStreamVisitor {
    override fun onEntry(entry: ArchiveEntry) { /* open the output for entry */ }
    override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) { /* write */ }
})
Codecs.GZIP.decompress(fileSource, tar, limits)
tar.finish() // a TAR cut short inside a valid gzip fails here
```

`ArStreamWriter` and `ArStreamReader` do the same for Unix `ar`. The writer stores names longer
than 16 bytes inline, as BSD and macOS `ar` do and GNU `ar` reads, since a GNU name table would
have to come before every member. For a compressed `ar`, give `ArStreamReader` the source that
`codec.source` returns.

`CpioStreamWriter` and `CpioStreamReader` do the same for cpio. The writer writes newc or odc;
the crc dialect puts each body's sum in the header before the body, which a stream cannot know
yet, so `CpioWriter` writes it. The reader reports each record with the body it stores, so the
earlier links of a newc hard-link group, whose data comes with the last link, read as empty.

`ZipStreamWriter` writes a ZIP the same way, entry by entry from sources, with a data descriptor
after each file and ZIP64 where sizes or offsets need it; [Writing](writing.md#large-zip-archives)
shows it. A ZIP is read with `ZipReader`, which needs a seekable source.

## Limits on a decode

Every `decompress` takes an `ArchiveLimits`, which defaults to `ArchiveLimits.DEFAULT`. The
direct calls such as `Inflate.inflate`, `Gzip.decompress` and `Zlib.decompress` take one too.

```kotlin
val limits = ArchiveLimits {
    maxUncompressedBytes = 8L * 1024 * 1024
    maxCompressionRatio = 100
}
val decoded = Gzip.decompress(bytes, limits)
val tighter = limits.copy { maxUncompressedBytes = 1024 }
```

A violation throws `DecompressionBombException`. [Limits](limits.md) describes each setting
and what it does not cover.

## Bytes after the end

| Codec | After the last stream |
|---|---|
| gzip, bzip2, xz, lzip | Another stream, or zero bytes to the end of the input |
| zstd, LZ4 | Another frame, or a skippable frame, which their formats define for padding |
| zlib, raw DEFLATE and the others | Nothing |

Any other byte is an error.

## gzip and zlib checks

gzip checks the optional header CRC-16, the CRC-32 and ISIZE of each member, then joins all
members under one output budget. It accepts zero padding between and after members and
rejects any other trailing bytes. zlib checks Adler-32 and needs exactly one complete stream.
Raw DEFLATE also rejects bytes after its final block. A failed check throws
`ArchiveFormatException`.

## Lenient and partial decodes

Some writers do not follow the format to the letter: a zlib stream with a wrong Adler-32,
padding after the stream, or a file that was cut short. `InflateOptions` relaxes the checks
of raw DEFLATE and zlib one at a time. gzip takes limits only.

| Setting | Default | Effect |
| --- | --- | --- |
| `limits` | `ArchiveLimits.DEFAULT` | The output and ratio ceilings. They always throw. |
| `dictionary` | `null` | The preset dictionary of the stream. |
| `sizeHint` | 0 | The output size that you expect. An output of exactly this size needs no final copy. It is not a limit. |
| `allowTrailingData` | `false` | Ignore the bytes after the stream. |
| `verifyChecksum` | `true` | zlib only. `false` leaves the Adler-32 unread, so it can be wrong, cut short or missing. |
| `keepPartialOutput` | `false` | A damaged or cut-short stream gives the output decoded before the damage. |
| `onBlock` | `null` | Runs before each DEFLATE block with the input and output counts. Throw from it to stop the decode. |
| `stopAfterBytes` | -1 | Stop once the output has this many bytes, and return them. `isStopped` is then true, and the checksum and trailing data are not checked. |
| `usePlatformInflater` | `false` | On the JVM and Android, decode with `java.util.zip.Inflater` first. See below. |

A call with options returns an `InflateResult`. It holds the `output`, the `inputConsumed`
count of bytes that the stream took, and the `error` that `keepPartialOutput` kept.

```kotlin
// A stream inside a larger array: read it in place, then find what follows it.
val found = Inflate.inflate(file, start, file.size - start, InflateOptions { allowTrailingData = true })
val next = start + found.inputConsumed

// A zlib stream from a careless writer: take what can be decoded.
val lenient = InflateOptions {
    verifyChecksum = false
    allowTrailingData = true
    keepPartialOutput = true
}
val result = Zlib.decompress(stream, lenient)
if (!result.isComplete) println("damaged stream: ${result.error}")
```

`keepPartialOutput` covers damage only: `InflateException` and `ArchiveFormatException`. A
limit, a missing dictionary and an output too large for one array still throw. The ratio
limit compares the output with the length of the range, so keep the range close to the
stream.

## Platform zlib on the JVM and Android

`java.util.zip` runs the platform's native zlib, which inflates several times faster than the
pure decoder. Ask for it per call:

```kotlin
val fast = Zlib.decompress(stream, InflateOptions { usePlatformInflater = true })
val packed = Zlib.compress(data, DeflateOptions { usePlatformDeflater = true })
```

The inflate result is the same as without the setting. zlib and the pure decoder give the
same bytes for every valid stream. Damage, a limit, trailing data, a dictionary or `onBlock`
send the call to the pure decoder, which then gives its usual result or error.

The deflate output differs from the pure encoder's, and any DEFLATE decoder reads both. A
dictionary, a window below 15 bits and the RLE and FIXED strategies use the pure encoder.
Other platforms ignore both settings.

## System libz on Apple platforms

On iOS, macOS, tvOS and watchOS, the optional `archivekodec-accel-apple` module hands DEFLATE,
zlib and gzip to the libz the OS ships (nothing native is bundled):

```kotlin
val codecs = AppleCodecs.register(Codecs.REGISTRY)
val text = AppleCodecs.GZIP.decompress(packed, limits)
```

Whole-array decoding goes to libz and falls back to the pure codec whenever libz did not read
the whole input cleanly to the end of the stream within the [limits](limits.md), so results,
errors and limit errors are those of the pure codecs. Plain-level encoding (0 to 9) goes to
libz too, which writes libz's bytes rather than the pure encoder's. Streaming calls and other
encoder options stay with the pure codecs. Node.js has the same through
`archivekodec-accel-node` ([JavaScript](javascript.md)).

## gzip header metadata

`Gzip` reads and writes the optional fields of a gzip member header:

```kotlin
val header = GzipHeader {
    name = "report.txt"
    comment = "monthly report"
    mtimeEpochSeconds = 1_700_000_000L
    os = 3 // Unix
    hasHeaderCrc = true
}
val member = Gzip.compress(bytes, header)
val originalName = Gzip.readHeader(member)?.name
```

`Gzip.compress(bytes)` without a header writes reproducible output: MTIME 0, OS 255
(unknown), XFL 0 and no optional fields. The rules for the fields:

- `name` and `comment` are ISO 8859-1 text without NUL. `null` leaves the field out, and an
  empty string writes an empty field. The name is stored as given and is not made safe for
  a file system.
- `mtimeEpochSeconds` must fit an unsigned 32-bit value. `os` and `extraFlags` must fit one
  unsigned byte. `extraFlags` is informational and does not select a level.
- `extra` holds up to 65,535 raw bytes, without XLEN.
- `isText` sets FTEXT and does not convert the payload.
- `hasHeaderCrc` writes FHCRC as the low 16 bits of the header's CRC-32.

`readHeader` reads only the header of the first member. It returns `null` when the first two
bytes are not the gzip magic, and throws `ArchiveFormatException` for a damaged header or a
bad header CRC. It does not decode or check the payload, so use `Gzip.decompress` for that.

## Other codec notes

- `Codecs.SNAPPY` is raw Snappy blocks and `Codecs.SNAPPY_FRAMED` is the standard `.sz`
  framing. The `Snappy` object also has `frameCompress` and `frameDecompress`.
- Brotli's 120 KB static dictionary ships in the core as 58 KB of raw DEFLATE. It is inflated
  the first time a stream uses it, so a process that never decodes brotli never pays for it.
- `Codecs.PPMD` is PPMd var.I revision 1 in the framing of ZIP method 98. The 7z reader
  decodes 7z's var.H itself. Both allocate the model memory that the header names, and
  `ArchiveLimits.maxDecoderMemory` (256 MiB by default) caps it before the allocation.

## Image and e-book codecs

These codecs serve image and document formats. Each takes an expected size, can keep the bytes
before damage, and returns a `DecodeResult` with the `output`, the `inputConsumed` count and
the kept `error`.

```kotlin
val pdf = Lzw.decode(stream)                                         // PDF LZWDecode, TIFF LZW
val gif = Lzw.decode(data, LzwOptions.gif(minimumCodeSize), expectedSize = pixels).output
val tiff = PackBits.decode(strip, PackBitsOptions.DEFAULT, expectedSize = rowBytes * rows).output
val runLength = PackBits.decode(stream, PackBitsOptions.PDF_RUN_LENGTH).output
val text = PalmDoc.decode(record)                                    // a PalmDOC or MOBI text record
val mobi = HuffCdic(huffRecord, cdicRecords).decode(record, 0, record.size - trailingEntries)
val book = HuffCdic.encode(textRecords)                              // book.huff, book.cdics, book.records
```

- `LzwOptions` picks the bit order, the literal size and early change. The decoder accepts data
  with or without a leading clear code and without the end code, as many PDF writers leave it
  out. `LzwOptions.TIFF_OLD_STYLE` reads the old-style TIFF LZW that libtiff still reads.
- `PackBitsOptions.variant` decides what the length byte 128 means: nothing in TIFF, the end
  of the data in PDF.
- A `HuffCdic` decoder keeps the phrases it has decoded, so use one from one thread at a time.
- `HuffCdic.encode` takes all the text records of a book and builds one phrase dictionary for
  them: the repeated substrings that save the most, found with a suffix array over
  `HuffCdicOptions.sampleSize` bytes of the book (4 MiB by default, about 20 bytes of memory
  each), kept or dropped by what they save in an optimal parse, plus the 256 single bytes. It
  returns the HUFF record, the CDIC records and the encoded records; append each record's
  trailing entries after it. On the four English Canterbury texts as one 1,185,883-byte book in
  4096-byte records, the records and dictionary take 421,937 bytes (35.6%), against 676,366
  (57.0%) for PalmDOC and 439,854 for `gzip -9` of the whole file. Calibre's reader decodes the output.
- `HuffmanCode.lengths(frequencies, maxLength)` and `HuffmanCode.canonicalCodes(lengths)` build
  the length-limited canonical Huffman codes of DEFLATE and lossless WebP.

## Compression ratios

The table gives the total compressed size of the 12 files of the
[Silesia Corpus](https://sun.aei.polsl.pl//~sdeor/index.php?page=silesia), 211,938,580 bytes,
each file compressed on its own, at every level each encoder takes, next to the reference
tool at the same level. Ratio is input bytes over output bytes. The last column is
ArchiveKodec's size over the reference's, so 1.010 means 1% larger.

Measured on 2026-12-18 at commit `d21d98f` (0.2.1-SNAPSHOT) on OpenJDK 21.0.13. The encoders
are common Kotlin, so the sizes do not depend on the platform. The references are gzip 1.12,
libdeflate 1.19, Zopfli 1.0.3, zlib 1.3 (through Python's `zlib` module), bzip2 1.0.8, XZ
Utils 5.4.5, lzip 1.24.1, zstd 1.5.5, brotli 1.1.0, lz4 1.9.4, lzop 1.04 with LZO 2.10,
ncompress 5.0 and 7-Zip 23.01. `xz` ran with `-T1`, so it wrote one block. `encoder(sink)` is
the streaming `EncoderSession`, written in 64 KiB pieces, and "level N" a `LevelOptions(N)`.
The ZIP rows count the member data only, and the 7z rows (`ppmd7z`) the packed stream.

| Codec | ArchiveKodec setting | ArchiveKodec bytes | Ratio | Reference setting | Reference bytes | Ratio | ArchiveKodec / reference |
| --- | --- | ---: | ---: | --- | ---: | ---: | ---: |
| gzip | default | 68,190,490 | 3.108 | `gzip -6` (default) | 68,227,893 | 3.106 | 0.999 |
| gzip | level 1 | 77,233,473 | 2.744 | `gzip -1` | 77,366,636 | 2.739 | 0.998 |
| gzip | level 2 | 74,979,144 | 2.827 | `gzip -2` | 75,111,953 | 2.822 | 0.998 |
| gzip | level 3 | 72,939,378 | 2.906 | `gzip -3` | 73,039,598 | 2.902 | 0.999 |
| gzip | level 4 | 70,974,705 | 2.986 | `gzip -4` | 71,045,043 | 2.983 | 0.999 |
| gzip | level 5 | 69,125,619 | 3.066 | `gzip -5` | 69,143,908 | 3.065 | 1.000 |
| gzip | level 7 | 67,904,536 | 3.121 | `gzip -7` | 67,930,298 | 3.120 | 1.000 |
| gzip | level 8 | 67,653,179 | 3.133 | `gzip -8` | 67,678,859 | 3.132 | 1.000 |
| gzip | level 9 | 67,605,824 | 3.135 | `gzip -9` | 67,631,918 | 3.134 | 1.000 |
| gzip | level 10 | 64,797,993 | 3.271 | `libdeflate-gzip -10` | 64,797,993 | 3.271 | 1.000 |
| gzip | level 11 | 64,694,787 | 3.276 | `libdeflate-gzip -11` | 64,694,787 | 3.276 | 1.000 |
| gzip | level 12 | 64,681,844 | 3.277 | `libdeflate-gzip -12` | 64,681,844 | 3.277 | 1.000 |
| gzip | Zopfli, 15 iterations | 64,713,222 | 3.275 | `zopfli` (15 iterations) | 64,713,222 | 3.275 | 1.000 |
| gzip | `encoder(sink)` | 68,192,557 | 3.108 | `gzip -6` (default) | 68,227,893 | 3.106 | 0.999 |
| zlib | default | 68,190,346 | 3.108 | zlib library, level 6 | 68,220,487 | 3.107 | 1.000 |
| deflate | default | 68,190,274 | 3.108 | zlib library, raw, level 6 | 68,220,415 | 3.107 | 1.000 |
| deflate64 | default | 66,531,775 | 3.186 | `7z -tzip -mm=Deflate64` (level 5) | 63,809,169 | 3.321 | 1.043 |
| bzip2 | default | 54,512,292 | 3.888 | `bzip2 -9` (default) | 54,506,769 | 3.888 | 1.000 |
| bzip2 | level 1 | 60,503,814 | 3.503 | `bzip2 -1` | 60,509,041 | 3.503 | 1.000 |
| bzip2 | level 2 | 58,103,900 | 3.648 | `bzip2 -2` | 58,105,272 | 3.647 | 1.000 |
| bzip2 | level 3 | 56,967,320 | 3.720 | `bzip2 -3` | 56,965,167 | 3.720 | 1.000 |
| bzip2 | level 4 | 56,184,383 | 3.772 | `bzip2 -4` | 56,184,537 | 3.772 | 1.000 |
| bzip2 | level 5 | 55,641,924 | 3.809 | `bzip2 -5` | 55,640,456 | 3.809 | 1.000 |
| bzip2 | level 6 | 55,314,997 | 3.831 | `bzip2 -6` | 55,315,155 | 3.831 | 1.000 |
| bzip2 | level 7 | 54,933,101 | 3.858 | `bzip2 -7` | 54,928,587 | 3.858 | 1.000 |
| bzip2 | level 8 | 54,693,287 | 3.875 | `bzip2 -8` | 54,693,308 | 3.875 | 1.000 |
| bzip2 | `encoder(sink)` | 54,570,380 | 3.884 | `bzip2 -9` (default) | 54,506,769 | 3.888 | 1.001 |
| lz4 | default | 98,396,721 | 2.154 | `lz4 -1` (default) | 100,934,427 | 2.100 | 0.975 |
| lz4 | level 2 | 98,396,721 | 2.154 | `lz4 -2` | 100,934,427 | 2.100 | 0.975 |
| lz4 | level 3 | 81,434,776 | 2.603 | `lz4 -3` | 81,434,811 | 2.603 | 1.000 |
| lz4 | level 4 | 79,906,508 | 2.652 | `lz4 -4` | 79,906,538 | 2.652 | 1.000 |
| lz4 | level 5 | 78,998,224 | 2.683 | `lz4 -5` | 78,998,251 | 2.683 | 1.000 |
| lz4 | level 6 | 78,491,177 | 2.700 | `lz4 -6` | 78,491,204 | 2.700 | 1.000 |
| lz4 | level 7 | 78,209,239 | 2.710 | `lz4 -7` | 78,209,269 | 2.710 | 1.000 |
| lz4 | level 8 | 78,065,144 | 2.715 | `lz4 -8` | 78,065,174 | 2.715 | 1.000 |
| lz4 | level 9 | 78,000,397 | 2.717 | `lz4 -9` | 77,992,601 | 2.717 | 1.000 |
| lz4 | level 10 | 77,965,165 | 2.718 | `lz4 -10` | 77,704,815 | 2.727 | 1.003 |
| lz4 | level 11 | 77,481,680 | 2.735 | `lz4 -11` | 77,425,399 | 2.737 | 1.001 |
| lz4 | level 12 | 77,375,390 | 2.739 | `lz4 -12` | 77,372,720 | 2.739 | 1.000 |
| lz4 | default | 98,396,721 | 2.154 | `lz4 -9` | 77,992,601 | 2.717 | 1.262 |
| lz4 | `linkedBlocks = true` | 98,349,451 | 2.155 | `lz4 -1 -BD` | 100,883,728 | 2.101 | 0.975 |
| lz4 | `encoder(sink)` | 98,397,216 | 2.154 | `lz4 -1` (default) | 100,934,427 | 2.100 | 0.975 |
| lzop | default | 101,158,272 | 2.095 | `lzop -3` (default) | 101,036,657 | 2.098 | 1.001 |
| lzop | default | 101,158,272 | 2.095 | `lzop -1` | 101,914,918 | 2.080 | 0.993 |
| lzop | default | 101,158,272 | 2.095 | `lzop -9` | 76,317,298 | 2.777 | 1.325 |
| compress | default | 88,446,916 | 2.396 | `compress -b16` (default) | 93,573,664 | 2.265 | 0.945 |
| lzw | default | 107,337,405 | 1.975 | none |  |  |  |
| snappy | default | 97,121,259 | 2.182 | none |  |  |  |
| snappy-framed | default | 100,156,136 | 2.116 | none |  |  |  |
| packbits | default | 201,554,993 | 1.052 | none |  |  |  |
| palmdoc | 4,096-byte records | 117,958,837 | 1.797 | none |  |  |  |
| zstd | default | 66,435,476 | 3.190 | `zstd -3` (default) | 66,547,664 | 3.185 | 0.998 |
| zstd | level -7 | 109,197,656 | 1.941 | `zstd --fast=7` | 109,492,172 | 1.936 | 0.997 |
| zstd | level -6 | 106,351,536 | 1.993 | `zstd --fast=6` | 106,571,527 | 1.989 | 0.998 |
| zstd | level -5 | 102,878,104 | 2.060 | `zstd --fast=5` | 103,121,703 | 2.055 | 0.998 |
| zstd | level -4 | 98,573,922 | 2.150 | `zstd --fast=4` | 98,851,198 | 2.144 | 0.997 |
| zstd | level -3 | 94,582,722 | 2.241 | `zstd --fast=3` | 94,706,552 | 2.238 | 0.999 |
| zstd | level -2 | 90,407,590 | 2.344 | `zstd --fast=2` | 90,489,696 | 2.342 | 0.999 |
| zstd | level -1 | 86,918,646 | 2.438 | `zstd --fast=1` | 87,010,944 | 2.436 | 0.999 |
| zstd | level 1 | 73,351,768 | 2.889 | `zstd -1` | 73,448,492 | 2.886 | 0.999 |
| zstd | level 2 | 69,411,752 | 3.053 | `zstd -2` | 69,542,409 | 3.048 | 0.998 |
| zstd | level 4 | 65,226,825 | 3.249 | `zstd -4` | 65,379,309 | 3.242 | 0.998 |
| zstd | level 5 | 63,223,006 | 3.352 | `zstd -5` | 63,098,042 | 3.359 | 1.002 |
| zstd | level 6 | 61,634,209 | 3.439 | `zstd -6` | 61,607,167 | 3.440 | 1.000 |
| zstd | level 7 | 60,624,958 | 3.496 | `zstd -7` | 60,646,883 | 3.495 | 1.000 |
| zstd | level 8 | 60,098,928 | 3.526 | `zstd -8` | 60,078,954 | 3.528 | 1.000 |
| zstd | level 9 | 59,448,306 | 3.565 | `zstd -9` | 59,429,344 | 3.566 | 1.000 |
| zstd | level 10 | 58,694,178 | 3.611 | `zstd -10` | 58,739,362 | 3.608 | 0.999 |
| zstd | level 11 | 58,336,727 | 3.633 | `zstd -11` | 58,327,547 | 3.634 | 1.000 |
| zstd | level 12 | 58,055,130 | 3.651 | `zstd -12` | 58,274,415 | 3.637 | 0.996 |
| zstd | level 13 | 57,496,056 | 3.686 | `zstd -13` | 58,038,021 | 3.652 | 0.991 |
| zstd | level 14 | 57,338,492 | 3.696 | `zstd -14` | 57,632,324 | 3.677 | 0.995 |
| zstd | level 15 | 57,042,751 | 3.715 | `zstd -15` | 57,255,833 | 3.702 | 0.996 |
| zstd | level 16 | 55,649,760 | 3.808 | `zstd -16` | 55,326,610 | 3.831 | 1.006 |
| zstd | level 17 | 54,586,703 | 3.883 | `zstd -17` | 54,276,461 | 3.905 | 1.006 |
| zstd | level 18 | 53,718,823 | 3.945 | `zstd -18` | 53,451,032 | 3.965 | 1.005 |
| zstd | level 19 | 53,289,955 | 3.977 | `zstd -19` | 53,024,573 | 3.997 | 1.005 |
| zstd | level 20 | 53,289,824 | 3.977 | `zstd -20` | 52,631,363 | 4.027 | 1.013 |
| zstd | level 21 | 53,273,193 | 3.978 | `zstd -21` | 52,537,954 | 4.034 | 1.014 |
| zstd | level 22 | 53,264,742 | 3.979 | `zstd -22` | 52,528,526 | 4.035 | 1.014 |
| zstd | `encoder(sink)` | 67,491,546 | 3.140 | `zstd -3` (default) | 66,547,664 | 3.185 | 1.014 |
| brotli | default | 49,564,563 | 4.276 | `brotli -q 11` (default) | 49,564,563 | 4.276 | 1.000 |
| brotli | default | 49,564,563 | 4.276 | `brotli -q 1` | 74,247,418 | 2.854 | 0.668 |
| brotli | level 0 | 78,667,800 | 2.694 | `brotli -q 0` | 78,667,800 | 2.694 | 1.000 |
| brotli | level 1 | 74,247,418 | 2.854 | `brotli -q 1` | 74,247,418 | 2.854 | 1.000 |
| brotli | level 2 | 68,030,056 | 3.115 | `brotli -q 2` | 68,030,056 | 3.115 | 1.000 |
| brotli | level 3 | 67,367,063 | 3.146 | `brotli -q 3` | 67,367,063 | 3.146 | 1.000 |
| brotli | level 4 | 64,205,968 | 3.301 | `brotli -q 4` | 64,205,968 | 3.301 | 1.000 |
| brotli | level 5 | 59,590,621 | 3.557 | `brotli -q 5` | 59,590,621 | 3.557 | 1.000 |
| brotli | level 6 | 58,441,679 | 3.626 | `brotli -q 6` | 58,441,679 | 3.626 | 1.000 |
| brotli | level 7 | 57,530,218 | 3.684 | `brotli -q 7` | 57,530,218 | 3.684 | 1.000 |
| brotli | level 8 | 56,865,010 | 3.727 | `brotli -q 8` | 56,865,010 | 3.727 | 1.000 |
| brotli | level 9 | 56,293,422 | 3.765 | `brotli -q 9` | 56,293,422 | 3.765 | 1.000 |
| brotli | level 10 | 50,848,516 | 4.168 | `brotli -q 10` | 50,848,516 | 4.168 | 1.000 |
| brotli | level 11 | 49,564,563 | 4.276 | `brotli -q 11` (default) | 49,564,563 | 4.276 | 1.000 |
| brotli | `encoder(sink)` | 74,247,418 | 2.854 | `brotli -q 1 -w 22` on a pipe | 74,247,418 | 2.854 | 1.000 |
| brotli | `encoder(sink)`, level 0 | 78,667,800 | 2.694 | `brotli -q 0 -w 22` on a pipe | 78,667,800 | 2.694 | 1.000 |
| brotli | `encoder(sink)`, level 1 | 74,247,418 | 2.854 | `brotli -q 1 -w 22` on a pipe | 74,247,418 | 2.854 | 1.000 |
| brotli | `encoder(sink)`, level 2 | 68,054,397 | 3.114 | `brotli -q 2 -w 22` on a pipe | 68,054,397 | 3.114 | 1.000 |
| brotli | `encoder(sink)`, level 3 | 67,385,837 | 3.145 | `brotli -q 3 -w 22` on a pipe | 67,385,837 | 3.145 | 1.000 |
| brotli | `encoder(sink)`, level 4 | 65,419,594 | 3.240 | `brotli -q 4 -w 22` on a pipe | 65,419,594 | 3.240 | 1.000 |
| brotli | `encoder(sink)`, level 5 | 60,774,735 | 3.487 | `brotli -q 5 -w 22` on a pipe | 60,774,735 | 3.487 | 1.000 |
| brotli | `encoder(sink)`, level 6 | 59,482,791 | 3.563 | `brotli -q 6 -w 22` on a pipe | 59,482,791 | 3.563 | 1.000 |
| brotli | `encoder(sink)`, level 7 | 58,031,417 | 3.652 | `brotli -q 7 -w 22` on a pipe | 58,031,417 | 3.652 | 1.000 |
| brotli | `encoder(sink)`, level 8 | 57,367,537 | 3.694 | `brotli -q 8 -w 22` on a pipe | 57,367,537 | 3.694 | 1.000 |
| brotli | `encoder(sink)`, level 9 | 56,817,967 | 3.730 | `brotli -q 9 -w 22` on a pipe | 56,817,967 | 3.730 | 1.000 |
| brotli | `encoder(sink)`, level 10 | 51,710,250 | 4.099 | `brotli -q 10 -w 22` on a pipe | 51,710,250 | 4.099 | 1.000 |
| brotli | `encoder(sink)`, level 11 | 50,332,587 | 4.211 | `brotli -q 11 -w 22` on a pipe | 50,332,587 | 4.211 | 1.000 |
| ppmd | default | 50,286,473 | 4.215 | `7z -tzip -mm=PPMd:o=6:mem=16m` | 50,159,523 | 4.225 | 1.003 |
| ppmd | default | 50,286,473 | 4.215 | `7z -tzip -mm=PPMd` (level 5) | 50,286,473 | 4.215 | 1.000 |
| ppmd | level 1 | 55,792,034 | 3.799 | `7z -tzip -mm=PPMd -mx=1` | 55,792,034 | 3.799 | 1.000 |
| ppmd | level 2 | 53,630,773 | 3.952 | `7z -tzip -mm=PPMd -mx=2` | 53,630,773 | 3.952 | 1.000 |
| ppmd | level 3 | 52,273,460 | 4.054 | `7z -tzip -mm=PPMd -mx=3` | 52,273,460 | 4.054 | 1.000 |
| ppmd | level 4 | 51,154,613 | 4.143 | `7z -tzip -mm=PPMd -mx=4` | 51,154,613 | 4.143 | 1.000 |
| ppmd | level 5 | 50,286,473 | 4.215 | `7z -tzip -mm=PPMd -mx=5` | 50,286,473 | 4.215 | 1.000 |
| ppmd | level 6 | 49,329,444 | 4.296 | `7z -tzip -mm=PPMd -mx=6` | 49,329,444 | 4.296 | 1.000 |
| ppmd | level 7 | 47,806,892 | 4.433 | `7z -tzip -mm=PPMd -mx=7` | 47,806,892 | 4.433 | 1.000 |
| ppmd | level 8 | 47,648,902 | 4.448 | `7z -tzip -mm=PPMd -mx=8` | 47,648,902 | 4.448 | 1.000 |
| ppmd | level 9 | 47,504,191 | 4.461 | `7z -tzip -mm=PPMd -mx=9` | 47,504,191 | 4.461 | 1.000 |
| ppmd7z | level 1 | 55,828,437 | 3.796 | `7z -m0=PPMd -mx=1` | 55,828,437 | 3.796 | 1.000 |
| ppmd7z | level 2 | 54,339,657 | 3.900 | `7z -m0=PPMd -mx=2` | 54,339,657 | 3.900 | 1.000 |
| ppmd7z | level 3 | 52,280,976 | 4.054 | `7z -m0=PPMd -mx=3` | 52,280,976 | 4.054 | 1.000 |
| ppmd7z | level 4 | 51,278,674 | 4.133 | `7z -m0=PPMd -mx=4` | 51,278,674 | 4.133 | 1.000 |
| ppmd7z | level 5 | 50,198,139 | 4.222 | `7z -m0=PPMd -mx=5` | 50,198,139 | 4.222 | 1.000 |
| ppmd7z | level 6 | 49,359,939 | 4.294 | `7z -m0=PPMd -mx=6` | 49,359,939 | 4.294 | 1.000 |
| ppmd7z | level 7 | 48,797,189 | 4.343 | `7z -m0=PPMd -mx=7` | 48,797,189 | 4.343 | 1.000 |
| ppmd7z | level 8 | 48,120,726 | 4.404 | `7z -m0=PPMd -mx=8` | 48,120,726 | 4.404 | 1.000 |
| ppmd7z | level 9 | 47,683,256 | 4.445 | `7z -m0=PPMd -mx=9` | 47,683,256 | 4.445 | 1.000 |
| lzma | default | 49,196,265 | 4.308 | `xz --format=lzma -6` (default) | 49,221,276 | 4.306 | 0.999 |
| lzma | default | 49,196,265 | 4.308 | `xz --format=lzma -9` | 48,780,457 | 4.345 | 1.009 |
| lzma2 | default | 49,201,067 | 4.308 | `xz --format=raw --lzma2=preset=6` | 49,232,609 | 4.305 | 0.999 |
| lzma2 | default | 49,201,067 | 4.308 | `xz --format=raw --lzma2=preset=9` | 48,794,742 | 4.343 | 1.008 |
| xz | default | 49,201,804 | 4.308 | `xz -6` (default) | 49,233,340 | 4.305 | 0.999 |
| xz | level 0 | 60,326,924 | 3.513 | `xz -0` | 62,590,492 | 3.386 | 0.964 |
| xz | level 1 | 58,409,788 | 3.628 | `xz -1` | 58,417,824 | 3.628 | 1.000 |
| xz | level 2 | 56,708,924 | 3.737 | `xz -2` | 56,716,756 | 3.737 | 1.000 |
| xz | level 3 | 55,751,452 | 3.801 | `xz -3` | 55,752,304 | 3.801 | 1.000 |
| xz | level 4 | 52,140,744 | 4.065 | `xz -4` | 52,128,188 | 4.066 | 1.000 |
| xz | level 5 | 49,984,332 | 4.240 | `xz -5` | 50,003,504 | 4.238 | 1.000 |
| xz | level 7 | 48,934,060 | 4.331 | `xz -7` | 48,967,424 | 4.328 | 0.999 |
| xz | level 8 | 48,776,172 | 4.345 | `xz -8` | 48,808,156 | 4.342 | 0.999 |
| xz | level 9 | 48,761,736 | 4.346 | `xz -9` | 48,795,480 | 4.343 | 0.999 |
| xz | `encoder(sink)` | 56,992,920 | 3.719 | `xz -6` (default) | 49,233,340 | 4.305 | 1.158 |
| lzip | default | 49,810,131 | 4.255 | `lzip -6` (default) | 49,787,570 | 4.257 | 1.000 |
| lzip | level 0 | 60,318,348 | 3.514 | `lzip -0` | 63,531,608 | 3.336 | 0.949 |
| lzip | level 1 | 61,353,435 | 3.454 | `lzip -1` | 61,346,808 | 3.455 | 1.000 |
| lzip | level 2 | 58,839,327 | 3.602 | `lzip -2` | 58,938,471 | 3.596 | 0.998 |
| lzip | level 3 | 56,328,975 | 3.763 | `lzip -3` | 56,324,291 | 3.763 | 1.000 |
| lzip | level 4 | 53,354,878 | 3.972 | `lzip -4` | 53,549,890 | 3.958 | 0.996 |
| lzip | level 5 | 51,548,818 | 4.111 | `lzip -5` | 51,527,511 | 4.113 | 1.000 |
| lzip | level 7 | 48,869,410 | 4.337 | `lzip -7` | 48,832,311 | 4.340 | 1.001 |
| lzip | level 8 | 48,462,106 | 4.373 | `lzip -8` | 48,475,929 | 4.372 | 1.000 |
| lzip | level 9 | 48,377,444 | 4.381 | `lzip -9` | 48,335,267 | 4.385 | 1.001 |
| lzip | `encoder(sink)` | 56,985,269 | 3.719 | `lzip -6` (default) | 49,787,570 | 4.257 | 1.145 |

- **Within 1% of the reference at every level:** DEFLATE, zlib and gzip at 1 to 9 against GNU
  gzip and zlib, at 10 to 12 against libdeflate and with Zopfli against `zopfli` (the same
  bytes); bzip2 at 1 to 9; LZ4 at 1 to 12 (`-1` and `-2` 2.5% smaller, 10 and 11 at most
  0.3% larger); zstd at `--fast=7` to 19, 0.9% smaller to 0.6% larger; brotli at every
  quality, one-shot and on a pipe, and PPMd var.I and var.H at every level (the same bytes as
  `brotli` and 7-Zip); xz, `.lzma`, LZMA2 and lzip at every preset, 5.1% smaller (preset 0) to
  0.1% larger.
- **Over 1%:** zstd 20 to 22 are 1.3% to 1.4% larger than `zstd -20` to `-22`, because this
  library's frames never declare a window above 8 MiB (below), and those levels take 32 to
  128 MiB; at 8 MiB they write what level 19 does. Deflate64 is 4.3% larger than 7-Zip's.
  lzop is 0.1% larger than `lzop -3`, the level it writes, and has no other levels.
- **Sessions:** the zstd, LZMA2, xz and lzip sessions stay within 1% of `compress` at the same
  level. The LZMA2, xz and lzip sessions without options use preset 3 to bound memory, so their
  output is larger than that of `-6`; with options they take the level given. The brotli
  session without options uses quality 1, the same bytes as `brotli -q 1`. The gzip, bzip2
  and LZ4 sessions cost 0.1% or less.
- **No reference tool:** Snappy, LZW, PackBits and PalmDOC. Unix compress is 5.5% smaller than
  ncompress in total, but per file it is 0.812 to 1.242 of ncompress's size.
- **No encoder at all (decode only):** the methods that only appear inside
  archives the library reads but does not write: LZX (CAB, WIM), XPRESS (WIM), RAR 1.5, 2.0,
  2.9 and RAR5 compression and the branch filters. [Format support](formats.md) lists them.

Each tool decoded ArchiveKodec's output of every row of its codec, and ArchiveKodec decoded each
tool's output, for every file: 3,389 decodes, all byte-exact. For Deflate64 and PPMd the
streams went through a ZIP member, and for PPMd var.H a one-file 7z archive, which 7-Zip
extracted and `ArchiveKodec.open` read. zlib and raw DEFLATE were checked against Python's
`zlib`.

By default no stream declares a window or dictionary above 8 MiB, whatever the input size: zstd
frames declare at most 8 MiB at any level (2 MiB at the default, as `zstd -3`), the most RFC 8878
asks a decoder to support, and the `.lzma`, LZMA2, xz and lzip writers at most 8 MiB up to level
6, the dictionary of `xz -6` and `lzip -6` (levels 7 to 9 take the tools' larger dictionaries).
The script checks the bound on the 12 files concatenated in name order, 211,938,580 bytes, with
each tool's memory held near it, at each codec's default:

| Codec | ArchiveKodec bytes | Ratio | Declared window | Decoded by |
| --- | ---: | ---: | ---: | --- |
| zstd | 66,446,620 | 3.190 | 2,097,152 | `zstd -q -dc --memory=8MiB` |
| lzma | 49,175,840 | 4.310 | 8,388,608 | `xz --format=lzma -dc --memlimit=10MiB` |
| lzma2 | 49,187,163 | 4.309 | not in the stream | `xz --format=raw --lzma2=dict=8MiB -dc --memlimit=10MiB` |
| xz | 49,187,224 | 4.309 | 8,388,608 | `xz -dc --memlimit=10MiB` |
| lzip | 49,785,292 | 4.257 | 8,388,608 | `lzip -dc` |

All five decoded byte-exact.

To reproduce the tables, with the reference tools on `PATH`, one codec at a time (all of them
at once write about 44 GB):

```sh
python3 scripts/compression-ratios.py --work /tmp/ratios --codecs zstd
```

The script downloads the corpus with `scripts/fetch-silesia.sh` and checks each file's SHA-256.
It writes `ratios.md` with this table and `ratios.json` with the size of every file, and exits
with an error if any decode differs. It measures no time. `--check` holds each ratio to
`benchmarks/ratio-targets-silesia.json` (`benchmarks/ratio-targets.json` with `--corpus
canterbury`, the gate CI runs).

## Memory

A whole-array call, `compress(bytes)` or `decompress(bytes)`, holds the input and the output.
The output grows by doubling and is copied to its exact size at the end, so for a moment it is
held about twice. The encoders add the working arrays below. The calls that stream, described in
[Stream both sides](#stream-both-sides), keep the windows in the last column instead.

From the code:

| Codec | Encoder working memory | `decompress(source, sink)` keeps |
| --- | --- | --- |
| DEFLATE, zlib, gzip | 128 KiB hash heads, up to 128 KiB of chains, two 16,384-entry token buffers; a session adds a 1 MiB piece and 32 KiB of history | The 32 KiB window and about 1 MiB of output |
| Deflate64 | As DEFLATE, with a 64 KiB window | The 64 KiB window and the output it has not yet passed on |
| bzip2 | One block of level × 100,000 bytes and about 26 bytes per block byte to sort and code it, 23 MB at level 9 | One block and its table, which `maxDecoderMemory` caps |
| LZMA, LZMA2, xz, lzip | Match chains of 4 bytes per dictionary byte (32 MiB at most) and 512 KiB of heads; the dictionary is the input size rounded up, at most 8 MiB; a session keeps two dictionaries of input, and 2 MiB more for LZMA2 and xz | The dictionary, or the declared size of a `.lzma` stream if smaller: at most 8 MiB for this library's streams |
| zstd | Match chains of 4 bytes per window byte (32 MiB at most); the window is the input up to 8 MiB, then 8 MiB; a session keeps two windows of input | The frame's window: at most 8 MiB for this library's frames |
| brotli | At quality 0 and 1 (a session without options), a hash table of up to 512 KiB and 640 KiB of command buffers per 512 KiB piece; from quality 2 a ring buffer of twice the window (8 MiB at a session's window 22) and a match finder of 256 KiB (quality 2) to 32 MiB (9), or 8 bytes per window byte at 10 and 11 | The stream's window, up to 16 MiB, or a large window, declared against `maxDecoderMemory` |
| PPMd | Without options (level 5), a model of up to 16 MiB, smaller for inputs under 1 MiB as 7-Zip does | The model the stream asks for, declared against `maxDecoderMemory` |
| LZ4 | 256 KiB of hash table; blocks up to 4 MiB; a session encodes 4 MiB frames | Two blocks, each at most 4 MiB (8 MiB in a legacy frame), and 128 KiB of history |
| lzop | 64 KiB of hash heads; 256 KiB blocks | One block, at most 64 MiB |
| Unix compress | A hash table for up to 65,536 codes | The 65,536-entry code table and 64 KiB of output |
| Snappy | A hash table of at most 64 KiB | Framed: one chunk, at most 64 KiB. Raw: (whole input) |
| LZW | A hash table of at most 64 KiB | The 4,096-entry code table and up to 1 MiB of output |
| PackBits | None | Up to 1 MiB of output |
| PalmDOC | 4 bytes per input byte of match chains, 16 KiB of heads | Up to 1 MiB of output, which matches reach back into |
| LZFSE | 512 KiB of match history and one block's literals and matches; a session keeps 1 MiB of input | The 256 KiB window and one block's payload and tables: about 3.4 MiB, declared against `maxDecoderMemory` |

`(whole input)` means the codec has no streaming decoder, which of the built-in codecs is true of raw Snappy alone, so `decompress(source, sink)` reads
the whole input and decodes it in memory. `ArchiveLimits.maxDecoderMemory`, 256 MiB by default,
caps the PPMd model, the bzip2 block table and the streaming windows before they are allocated;
[Limits](limits.md#decoder-memory) lists what it covers. A whole-array decode checks no window,
because it keeps the whole output anyway.

Measured: the smallest JVM heap (`-Xmx`, in MiB) at which one call on the largest Silesia file,
mozilla (51,220,480 bytes), succeeded in a child JVM. Each figure is a step of 16, 24, 32, 48,
64, 96, 128, 192, 256, 384, 512, 768, 1,024 or 1,536 MiB; the step below it failed. The
decodes read ArchiveKodec's own default output, and for `decompress(source, sink)` also the
reference tool's default output. Same commits as the ratios, OpenJDK 21.0.13, default garbage
collector.

| Codec | `compress` | `decompress` | `encoder(sink)` | `decompress(source, sink)`, tool's stream | `decompress(source, sink)`, own stream |
| --- | ---: | ---: | ---: | ---: | ---: |
| gzip | 128 | 128 | 16 | 16 | 16 |
| zlib | 128 | 192 | 16 | 16 | 16 |
| deflate | 128 | 192 | 16 | 16 | 16 |
| deflate64 | 128 | 192 |  |  |  |
| bzip2 | 128 | 192 | 32 | 16 | 16 |
| lzma | 128 | 192 |  | 16 | 16 |
| lzma2 | 128 | 192 |  |  |  |
| xz | 128 | 192 | 24 | 16 | 16 |
| lzip | 128 | 192 | 24 | 16 | 16 |
| zstd | 192 | 192 | 16 | 16 | 16 |
| lz4 | 128 | 192 | 24 | 16 | 16 |
| lzop | 128 | 192 |  | 16 | 16 |
| compress | 128 | 192 |  | 16 | 16 |
| ppmd | 128 | 192 |  |  |  |
| brotli | 384 | 192 |  |  |  |
| snappy | 128 | 96 |  |  |  |
| snappy-framed | 128 | 192 |  |  |  |
| lzw | 128 | 192 |  |  |  |
| packbits | 192 | 192 |  |  |  |

- brotli keeps 4 bytes of match chains per input byte and needs 384 MiB for a 49 MiB input.
  The other encoders need 128 to 192 MiB, two to four times the input.
- The streaming decoders read mozilla in 16 MiB, from the tools' streams and from this
  library's own.
- The zstd, LZMA2, xz, `.lzma` and lzip rows were measured again after the window bound. Before
  it, their `compress` needed 384 MiB, and streaming their own output needed 64 MiB (`.lzma`,
  zstd) or 96 MiB (xz, lzip), because the window grew with the input.

To reproduce the measured table:

```sh
python3 scripts/compression-ratios.py --work /tmp/ratios --memory
```

## Checksums

```kotlin
Crc32.of(bytes)        // 0xCBF43926 for "123456789"
Crc32c.of(bytes)
Adler32.of(bytes)
Crc64.of(bytes)        // CRC-64/XZ
XxHash32.hash(bytes)
```

`Crc32`, `Crc32c`, `Adler32` and `Crc64` implement `Checksum`, so they also work in steps
with `update`, `value` and `reset`. `XxHash32` is one call only. Both `update` and `hash`
take an `offset` and a `length`, and a missing `length` means the rest of the array:

```kotlin
val checksum = Crc32()
checksum.update(bytes, offset = 3)                       // bytes[3] to the end
checksum.update(bytes, offset = bytes.size, length = 0)  // a valid empty slice
val suffixHash = XxHash32.hash(bytes, offset = 3)
```

A negative or out-of-bounds slice throws `IllegalArgumentException` before the checksum
changes. A checksum instance holds mutable state, so use one per thread.
