# Limits

An archive or a compressed stream can ask for far more memory than its own size. A few
hundred bytes of bzip2 can expand to gigabytes, and a ZIP central directory can declare
millions of entries. `ArchiveLimits` caps what one call may produce, and every codec and
reader takes one.

## The settings

| Setting | Default | What it caps |
| --- | --- | --- |
| `maxUncompressedBytes` | 16 GiB | The output of one decode or one entry read. An array holds at most about 2 GiB |
| `maxCompressionRatio` | off (`Int.MAX_VALUE`) | Output bytes for each input byte |
| `maxEntries` | 1,000,000 | The entries of one listing |
| `maxSegments` | 100,000 | The pieces a reader follows: initramfs and cpio segments, volumes of a 7z, ZIP, RAR or CAB set, parts of a split WIM or RAR member, chunks of a DMG partition, extents of an HFS+ fork or a UDF file |
| `maxDecoderMemory` | 256 MiB | Memory that a header asks a decoder to allocate, and the phrases a HuffCdic decoder keeps |

A violation throws `DecompressionBombException`. Checks on entry names are options of the reader,
not limits: see [Entry names and Zip-Slip](entry-names.md).

## Build a policy

```kotlin
val limits = ArchiveLimits {
    maxUncompressedBytes = 64L * 1024 * 1024
    maxEntries = 10_000
}
val looser = limits.copy { maxEntries = 200_000 }
```

`ArchiveLimits.DEFAULT` holds the defaults, and `ArchiveLimits.UNBOUNDED` raises every
ceiling for trusted input. Java and Swift use
`ArchiveLimits.Builder`, set its properties and call `build()`.

A policy is an immutable snapshot, so a builder that changes later cannot change it. Every
number must be zero or more, and a negative one throws `IllegalArgumentException` when the
policy is built. Zero means zero: `maxEntries = 0` allows no entries.

## One call at a time

Limits apply to each call, and separate calls do not add up. A reader uses its policy for
the listing and as the default for each read. To cap the total output of several reads, share
an `ExtractionBudget`:

```kotlin
val budget = ExtractionBudget(64L * 1024 * 1024)
for (entry in reader.entries()) {
    val bytes = reader.read(entry, budget = budget) // throws once the total passes 64 MiB
}
```

Each read under a budget lowers its output cap to what the budget has left, so it stops as
soon as the total would pass. A failed read charges nothing. A budget is mutable and is meant
for one extraction on one thread.

A policy passed to `read(entry, limits)` replaces the reader's policy for that read only. It
does not change the ceiling that the listing used.

### Memory and disk

A call that writes to a sink holds little of its output, so the default allows large files. A call
that returns an array holds all of it. When input is not trusted, give such calls a lower limit:

```kotlin
val small = ArchiveLimits { maxUncompressedBytes = 32L * 1024 * 1024 }
ArchiveKodec.open(source).use { reader ->
    val manifest = reader.entries().first { it.name == "manifest.json" }
    val json = reader.read(manifest, small)          // in memory: at most 32 MiB
    reader.read(reader.entries().last(), fileSink)   // to disk: the default limit
}
```

### Compression layers

A `.tar.gz` is a compression layer around a TAR. The limits apply to each entry in it, as they do
in a plain `.tar`. The layer as a whole has the check for [skipped data](#skipped-data). An archive
that the library must hold decoded, such as an `.iso.gz` above 8 MiB, is one array, so
`maxUncompressedBytes` covers it.

## The compression ratio

`maxCompressionRatio` is the most output bytes that each input byte may give. When you set it,
every codec checks it before its output grows. ZIP checks the ratio of each entry, and
TAR, ar and cpio check their 1:1 ratio.

Holes in sparse TAR members and SquashFS files cost no input, so such a member's full size is
measured against the larger of its stored bytes and the size of the whole archive (the image's
used bytes for SquashFS). With a ratio set, a 10 KB archive cannot expand to gigabytes of
zeros, while sparse files in ordinary archives still read.

The ratio check is off by default, because valid data can pass any useful ceiling. zstd, bzip2,
brotli and Deflate64 store long runs of one byte in very few bytes:

| 100 MiB of zeros | Compressed size | Ratio |
| --- | --- | --- |
| bzip2 `-9` | 113 bytes | about 928,000:1 |
| zstd `-19` | 3,243 bytes | about 32,000:1 |
| brotli | 93 bytes | about 1,128,000:1 |

DEFLATE stays below 1,032:1, LZ4 below 255:1 and Snappy below 22:1. Set `maxCompressionRatio`
when your input uses only such codecs, or when you want to refuse repetitive data.

A streaming decode does not know the whole compressed size. It compares the output with the
input read so far, and only after 256 KiB of output, so a repetitive start does not fail.

### Skipped data

A solid 7z folder or a solid RAR stream compresses several files as one stream. To read a late
file, the reader decodes the files before it and drops their bytes. `maxUncompressedBytes`
covers the file that you asked for. The dropped bytes have a check of their own: once they pass
`maxUncompressedBytes` or 2 GiB, they may be at most 10,000 times their compressed size.

## Decoder memory

`maxDecoderMemory` caps the memory that a stream's header asks a decoder to allocate, and is
checked before that memory is allocated:

- the model of a PPMd stream (ZIP, 7z and RAR 2.9 PPMd blocks);
- the 4 MiB RAR 2.9 window and the RAR5 window;
- the bzip2 block table, 4 bytes for each byte of block size (3.6 MB at level 9);
- an LZMA literal table whose lc + lp is above 4 (up to 6 MiB);
- the windows of LHA members (4 KiB for `-lh1-` up to 1 MiB for `-lhx-`) and of LZFSE
  streams, which also hold a block's payload: about 3.4 MiB in all;
- the table of contents of a XAR archive, which is held whole;
- the signature and main headers of an RPM package, which are held whole;
- the property list of a DMG image, held whole, and each chunk, decoded whole: its packed and
  its decoded size (1 MiB as `hdiutil` writes them, at most 64 MiB);
- the inline extended attributes of an HFS+ volume, which are held for the listing;
- the dictionary window of a streamed xz, lzip or `.lzma` decode, and the window of a streamed
  zstd frame. A whole-array decode needs no window beyond its output, so it does not check them.

HuffCdic is the exception to "up front": it counts the phrases it decodes and keeps, across
all of a decoder's calls, and throws once they pass the limit.

A violation throws `DecompressionBombException`. [Memory](compression.md#memory) gives each
codec's figures.

## Entry counts

A listing counts entries as it parses and throws before it keeps one entry too many.
Directories and cpio hard-link records count. The ar symbol and name tables, TAR metadata
records and cpio trailers do not count. ZIP also checks the count that its directory declares
before loading it, and counts the actual records, so a wrong count cannot get past the
ceiling. A failed listing is not cached.

```kotlin
val limits = ArchiveLimits { maxEntries = 5_000_000 }
ArchiveKodec.open(source) { this.limits = limits }.use { reader ->
    for (entry in reader.entries()) {
        val data = reader.read(entry)
    }
}
```

`maxSegments` applies to `InitramfsReader`, where it counts empty segments too, and to
`CpioReader`; to the volumes a multi-volume 7z, a split ZIP, a RAR set or a CAB set joins; to
the parts of a split WIM and of a RAR member that spans volumes; to the chunks of each DMG
partition; and to the extents of each HFS+ fork and UDF file. Lowering it for one of these
lowers it for all of them.

## What the limits do not cover

- Structural checks are always on. A ZIP member that overlaps the next one or the directory
  fails, even under `ArchiveLimits.UNBOUNDED`.
- No API opens an archive inside another archive, so there is no nesting limit. The one
  exception is the one compression layer that `ArchiveKodec.open` removes, and the same
  policy applies to it.
- A result must fit one `ByteArray`. An entry larger than that can be listed, but a read into
  a `ByteArray` fails with an `ArchiveException`. Unencrypted ZIP members that are stored,
  DEFLATE, Deflate64, bzip2, zstd or xz can be read into a sink instead, as [Reading archives](reading.md#read-into-a-sink)
  shows.
