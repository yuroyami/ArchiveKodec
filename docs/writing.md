# Writing archives

ArchiveKodec writes ZIP, TAR, ar, cpio, [7z](#7z), ISO 9660 and SquashFS. Each writer takes a list of `FileSpec` values, or
of the format-neutral [`EntrySpec`](#entryspec), and returns the whole archive as one `ByteArray`. For an archive too large for memory, each
format also has a stream writer: [`ZipStreamWriter`](#large-zip-archives) and
[`SevenZipStreamWriter`](#7z) here, and the TAR, ar and cpio ones in
[Compression](compression.md#stream-both-sides). A writer is not reachable from the
`ArchiveKodec` object, so import it directly.

Every `FileSpec` keeps its own copy of the data, so a later change to your array or builder
cannot change it. Configure one with `FileSpec(name, data) { ... }` or `spec.copy { ... }`,
and with `FileSpec.Builder(name, data).build()` from Java.

No writer makes a name safe for a file system. Each one keeps names, duplicates and member
order as given, and leaves the mapping from file system names to you, except
[`archive`](#archive-a-folder), which names the entries of a folder for you.

To add or remove members of an existing ZIP without writing it again, see
[Edit a ZIP in place](#edit-a-zip-in-place).

## EntrySpec

An `EntrySpec` describes one entry for any writer: its name and `EntryType`, its data (bytes,
or a `ByteSource` with its size), a link target, the mode, uid and gid, owner and group names,
the modification, access, change and creation times as `ArchiveTime` (seconds and
nanoseconds), device numbers, extended attributes, Windows attributes, a comment, the holes of
a sparse file, and a compression method with its options.

```kotlin
val tar = TarWriter.writeEntries(
    listOf(
        EntrySpec.directory("app") { mode = 0x1ED },
        EntrySpec.file("app/run", script) { mode = 0x1ED; lastModified = ArchiveTime(1_700_000_000, 250_000_000) },
        EntrySpec.symbolicLink("app/current", "run"),
        EntrySpec.hardLink("app/run2", "app/run"),
        EntrySpec("app/disk.img") { data(image); holes = listOf(EntrySpec.Hole(4096, image.size - 8192L)) },
    ),
    ArchiveWriteOptions { strict = true },
)
```

`ZipWriter.writeEntries`, `TarWriter.writeEntries`, `ArWriter.writeEntries`,
`CpioWriter.writeEntries`, `SevenZipWriter.writeEntries`, `IsoWriter.writeEntries` and `SquashfsWriter.writeEntries` take a list of them with
`ArchiveWriteOptions`, and `ZipStreamWriter.put`, `TarStreamWriter.put` and `SevenZipStreamWriter.put` take one at a time,
reading a source as they go. Each writer's documentation lists what its format cannot
hold. It drops that metadata, or with `strict = true` throws `ArchiveFormatException` naming
it, and it refuses a type the format has no record for:

| Writer | Types | Dropped |
| --- | --- | --- |
| ZIP | files, directories, symbolic links | uid, gid, owner and group names, access, change and creation times, extended attributes, Windows attributes; times are kept to the second |
| TAR | all but sockets | Windows attributes, the method |
| ar | files | owner and group names, access, change and creation times, extended attributes, Windows attributes, the comment, the method |
| cpio | all | the same as ar |
| 7z | files, directories, symbolic links | uid, gid, owner and group names, the change time, extended attributes, the comment; times are kept to 100 ns |
| ISO 9660 | all | owner and group names, extended attributes, Windows attributes other than hidden, the comment; without Rock Ridge also modes, ids, access and change times, links, devices, FIFOs and sockets |
| SquashFS | all | access, change and creation times, owner and group names, Windows attributes, the comment, the method and options, extended attributes outside `user.`, `trusted.` and `security.`; times are kept to the second |

A sparse file's holes must hold zeros. TAR stores it as pax GNU sparse 1.0, SquashFS stores
every block of zeros as a hole whether or not it is listed, and the other formats store the
zeros.

## 7z

```kotlin
val archive = SevenZipWriter.writeEntries(
    entries,
    ArchiveWriteOptions { codecs = Codecs.REGISTRY },
    SevenZipWriteOptions {
        methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2())   // filters, then one method
        solidBlockSize = 64L shl 20                                   // -ms=64m
        password = secret                                             // AES-256 for the data
        encryptHeaders = true                                         // and the names (-mhe=on)
    },
)
```

`SevenZipWriter` writes what `7z a` writes: LZMA2 in one solid folder by default, with an
LZMA-compressed header. `SevenZipWriteOptions` sets the rest:

| Setting | Default | Rule |
| --- | --- | --- |
| `methods` | `listOf(SevenZipCoder.lzma2())` | Up to three filters (`delta`, `branch`), then one method: `COPY`, `lzma`, `lzma2`, `ppmd`, `bzip2`, `deflate` or `deflate64`, each with its codec options. `BCJ2` goes first, with one method; its call and jump streams take LZMA and its range coder stream is stored, as `7z -mf=BCJ2` writes them |
| `solid` | `true` | `false` gives each file its own folder (`-ms=off`) |
| `solidBlockFiles`, `solidBlockSize` | no limit | A solid folder takes at most this many files, and a file that would take it past this many bytes starts a new one (`-ms=Nf`, `-ms=Nb`) |
| `compressHeaders` | `true` | `-mhc` |
| `password`, `encryptHeaders` | none, `false` | AES-256 for every folder, and for the header too with `encryptHeaders` (`-mhe=on`) |
| `keyDerivationPower` | 19 | 2^19 SHA-256 rounds, as 7-Zip; at most 24 |
| `crypto` | `BuiltInCryptoProvider` | AES and the random salt and IVs |

LZMA, LZMA2, delta and the branch filters need no registry (`SevenZipWriter.METHODS`). PPMd,
bzip2, Deflate and Deflate64 need their modules: pass `Codecs.REGISTRY`, or
`PpmdCodecs.register(SevenZipWriter.METHODS)` and the like, as `ArchiveWriteOptions.codecs`.
An entry whose `method` is set is written with that method and no filter; consecutive files
with the same coders share a solid folder, and others never do.

Each entry keeps its name, its modification, creation and access times, its Windows attributes
and its Unix mode in the high half of the attributes, as p7zip and 7-Zip on Unix store it. A
symbolic link's data is its target. An empty file or directory has no data stream, and an
archive with no entries is the 32-byte start header alone, as 7-Zip writes them. A RISC-V
filter is read by 7-Zip 24 and later. libarchive (`bsdtar`) reads no AES, no Deflate64 and no
folder with more than one filter before its method.

`SevenZipWriter.writeEntries(entries, sink, ...)` and `SevenZipStreamWriter` write to a
`RandomAccessSink`: each folder's packed data as it is encoded, then the header, then the
start header at offset 0, so only the coders' buffers are held. A BCJ2 folder is held whole.
Encryption aside, the same entries and options give the same bytes.

## ZIP

```kotlin
val bytes = ZipWriter.write(
    listOf(
        ZipWriter.FileSpec("readme.txt", text, ZipMethod.STORED),
        ZipWriter.FileSpec("data.bin", payload, ZipMethod.DEFLATED),
    ),
)
```

A `FileSpec` is stored or deflated by default, and the two-argument constructor deflates. Its
`deflateOptions` set the level and the other [encoder options](compression.md#encoder-options).
`ZipMethod.DEFLATE64` is written with any registry. `BZIP2`, `LZMA` (with the end marker and
flag bit 1, as 7-Zip writes it), `ZSTD` (93), `XZ` and `PPMD` need their modules' encoders: pass
the umbrella's `Codecs.REGISTRY`, or `LzmaCodecs.register(ZipWriter.METHODS)` and the like, as
`ZipWriter.write(files, codecs)` or as `ArchiveWriteOptions.codecs`. Without one the writer throws
`ArchiveUnsupportedException` naming the module. A spec's `options` set the level for these
methods, and an empty file is stored.
A spec can also record a time, a Unix mode and a comment:

```kotlin
val script = ZipWriter.FileSpec("run.sh", bytes, ZipMethod.STORED) {
    lastModifiedEpochSeconds = 1_700_000_000
    unixMode = 0b1000000111101101   // 0o100755: a regular, executable file
    comment = "build script"
}
val zip = ZipWriter.write(listOf(script), "archive comment")
```

- A time is written as a UTC DOS time, clamped to 1980 to 2107 with odd seconds rounded down.
  It is also written as an Info-ZIP extended timestamp when it fits a signed 32-bit value, and
  readers prefer that field, so the exact second survives.
- Without a time, both headers carry the reproducible 1980-01-01 00:00:00.
- A mode marks the entry as made on Unix and stores `st_mode` in the high 16 bits of the
  external attributes, as Info-ZIP does.
- Comments are UTF-8 and must fit 65,535 bytes.

Names are strict UTF-8 with bit 11 set in both headers. The writer checks every name before
it compresses anything, and throws `ArchiveFormatException` for a backslash, a leading slash,
a drive or device prefix, a `..` segment, an ASCII control character, malformed Unicode or a
name longer than 65,535 bytes. A colon is a prefix only in the first segment, so later
segments can hold one. The writer keeps `./a`, repeated slashes and trailing slashes as given.

The writer uses ZIP64 end records when there are more than 65,535 entries. Sizes and offsets
always use the classic 32-bit fields, because a `ByteArray` cannot reach 4 GiB.

To encrypt the files, pass a `ZipEncryption`, as [Encrypted archives](encryption.md#write)
shows.

### Large ZIP archives

`ZipWriter` holds every file and the whole archive in memory, so its output must fit one
`ByteArray`. When the files are large, or come from a file or a network stream, use
`ZipStreamWriter`. It reads each file from a `ByteSource`, compresses it as it reads, and
writes the archive to a `ByteSink` as it goes, so memory stays bounded whatever the file sizes,
and the archive can pass 4 GiB.

```kotlin
FileOutputStream("backup.zip").buffered().use { out ->
    val zip = ZipStreamWriter(ByteSink { b, offset, length -> out.write(b, offset, length) })
    FileInputStream("disk.img").use { input ->
        zip.putFile("disk.img", ByteSource { b, offset, length -> input.read(b, offset, length) },
            lastModifiedEpochSeconds = 1_700_000_000)
    }
    zip.putDirectory("logs")
    zip.finish("archive comment")
}
```

- It takes the same settings as a `FileSpec`: the method, time, Unix mode, comment and DEFLATE
  options, with the same name rules, and it writes the same metadata.
- The sizes and CRC-32 of a file are known only after its data, so each nonempty file is
  followed by a data descriptor, and the central directory at the end holds the real values.
- ZIP64 fields are added where a size, an offset or the entry count needs them.
- The writer keeps a small record per entry for the central directory, so its memory grows
  with the number of entries, not with their size.
- A failure after a call has written to the sink, from the source or the sink, leaves the
  archive incomplete, so the writer stops: every later call throws that failure again. A
  rejected argument, or a source that fails on its first read, writes nothing and the writer
  stays usable.
- It does not encrypt. Use `ZipWriter` with a `ZipEncryption` for that.
- A stored file with a data descriptor reads through the central directory, as `unzip`, 7-Zip,
  `java.util.zip.ZipFile` and `ZipReader` read it. `java.util.zip.ZipInputStream` and other
  readers that only read forward cannot tell where its data ends, so deflate the files for
  them.

### Edit a ZIP in place

`ZipEditor` adds and removes members of an existing archive without rewriting the members it
keeps. It reads through a `RandomAccessSource` and writes through a `RandomAccessSink` over the
same bytes, such as a file opened twice with `archivekodec-io`:

```kotlin
// A source's size is fixed when it opens, so each edit opens the file again.
fun edit(path: String, change: (RandomAccessSource, RandomAccessSink) -> Unit) {
    val source = FileRandomAccessSource(path)
    val sink = try { FileRandomAccessSink(path, truncate = false) } catch (e: Throwable) { source.close(); throw e }
    try {
        change(source, sink)
    } finally {
        sink.close()
        source.close()
    }
}
edit(path) { source, sink -> ZipEditor.append(source, sink, listOf(EntrySpec.file("notes.txt", notes))) }
edit(path) { source, sink -> ZipEditor.delete(source, sink, listOf("old/log.txt"), compact = true) }
val smaller = ZipEditor.delete(zipBytes, listOf("big.bin"))  // or on a ByteArray
```

- `append` writes the new entries where the central directory began, as `ZipStreamWriter`
  writes them, then the old directory records, the new ones and new end records. The members
  before it are not read or touched.
- `delete` writes the directory again without the removed records. Their data stays in the
  file, unreachable, unless `compact = true`: then the members after them move down and their
  offsets follow. A compacting delete cannot be undone half way, so copy the archive first
  when that matters. A failed `append`, or a failed `delete` without compaction, writes the
  old directory back and cuts the file to its old size.
- Kept members' records are copied byte for byte: names, comments, extra fields, ZIP64
  fields, data descriptors and encryption (ZipCrypto, WinZip AES, strong encryption). The
  archive comment and a self-extracting prefix stay. ZIP64 end records are written when the
  count, size or offset of the directory needs them.
- Split and spanned archives, an encrypted central directory and an `append` of a name the
  archive already holds are refused before anything is written. A central directory digital
  signature is dropped, since it no longer matches.
- The sink must support `truncate` whenever the archive shrinks: `ByteArrayRandomAccessSink`
  and `FileRandomAccessSink` do.

Archives edited this way pass `unzip -t`, `zipinfo` and `7z t`, whether they came from
ArchiveKodec, `java.util.zip`, Info-ZIP `zip` (with descriptors, ZIP64 or ZipCrypto) or 7-Zip
(with AES).

## Archive a folder

`archive` in `archivekodec-io` is the mirror of [`extract`](files.md#extract-entries): it
walks a folder and writes it to a file as ZIP, TAR, cpio, 7z, ISO 9660 or SquashFS, reading
each file as it writes it.

```kotlin
archive(Path("site"), Path("site.tar.gz"), ArchiveFormat.TAR,
    FolderArchiveOptions { compression = Codecs.GZIP },
    progress = { done, total -> bar.update(done, total) })
```

- Entries are named by their path below the folder, with `/`, in sorted order, a folder before
  its contents, so the same folder gives the same bytes on every run.
- kotlinx-io gives a file's type and size and nothing else, so entries carry no mode, owner or
  times. Set them in `customize`, which also chooses a ZIP method per file.
- Symbolic links are stored as links with a relative target by default
  (`FolderLinks.RECORD`), and a link that leads out of the folder, or nowhere, is refused with
  `ArchivePathException`, the check `extract` makes with `PathGuard.resolveLink`.
  `FOLLOW_OUTSIDE` archives what such links point to, `FOLLOW` follows every link, and `SKIP`
  leaves links out. Hard links become separate files; devices, FIFOs and sockets are left out.
- TAR and cpio can be compressed whole with any streaming `Encoder` (`.tar.gz`, `.tar.xz`,
  `.tar.zst`). The output file is deleted when archiving fails or is cancelled, and an output
  file inside the folder is left out.
- 7z, ISO 9660 and SquashFS are written with their writers' default settings, through the
  umbrella's `Codecs.REGISTRY` unless `writeOptions` names a registry, and cannot take a
  `compression`. For other settings pass `folderEntries(folder)` to `SevenZipWriter`,
  `IsoWriter` or `SquashfsWriter` with a `FileRandomAccessSink`.
- Other formats throw `ArchiveUnsupportedException`; `folderEntries(folder)` returns the same
  entries for any writer that takes `EntrySpec`s.

## TAR

```kotlin
val tar = TarWriter.write(
    listOf(
        TarWriter.FileSpec("dir/", byteArrayOf()) {
            isDirectory = true
            mode = 0x1ED // octal 0755
        },
        TarWriter.FileSpec("dir/file.txt", bytes),
    ),
)
val tarGzip = ArchiveKodec.gzip.compress(tar)
```

`TarWriter` writes `FileSpec` files and directories with ustar headers. A name above 100 UTF-8
bytes goes into the ustar prefix field when a split fits, and into a GNU long-name record
otherwise, so no name is cut. An empty archive is two zero blocks.

| Setting | Default | Rule |
| --- | --- | --- |
| `isDirectory` | `false` | A directory has an empty body. A name that ends in a slash must be a directory |
| `mode` | octal `0644` | Permission bits only, from `0000` to `7777` |
| `uid`, `gid` | 0 | Seven octal digits |
| `modificationTime` | 0 | Unix seconds, zero or more, eleven octal digits |

Empty names, NUL and malformed Unicode are rejected. Compression is a separate codec call, as
the example shows.

[`EntrySpec`](#entryspec)s give the rest of pax, as GNU tar and bsdtar write `--format=pax`:
symbolic and hard links, character and block devices and FIFOs, and a pax record wherever ustar
falls short: long names and link targets, sizes from 8 GiB, nanosecond and out-of-range times,
access, change and creation times, large ids, owner and group names, comments and extended
attributes (`SCHILY.xattr.*`, which `tar --xattrs` and bsdtar restore). Device numbers past seven
octal digits use GNU's base-256 form, and sparse files are pax GNU sparse 1.0.

## ar

```kotlin
val archive = ArWriter.write(
    listOf(
        ArWriter.FileSpec("debian-binary", "2.0\n".encodeToByteArray()),
        ArWriter.FileSpec("control.tar.gz", controlTarGzip),
        ArWriter.FileSpec("data.tar.gz", dataTarGzip),
    ),
)
```

`ArWriter` writes GNU headers, even-byte padding and a `//` table for long names. It keeps
UTF-8 base names, spaces and duplicates. It rejects empty and dot names, slashes,
backslashes, colons, ASCII control characters, malformed Unicode and the reserved names of
the symbol index. The settings are `modificationTime`, `uid`, `gid` and `mode`, and the
defaults are zero and octal `0100644`.

`ArWriter.write(files, ArWriter.NameStyle.BSD)` stores long names as BSD and macOS `ar` do,
as `#1/length` with the name at the start of the member's data; GNU `ar` and `bsdtar` read both
styles.

A spec's `symbols` lists the symbols its object file defines. When any member has symbols, the
writer adds a symbol index, as `ranlib` would: GNU's `/` member (big-endian offsets) first, or
for BSD a `__.SYMDEF SORTED` member with the symbols in byte order. The writer does not read
object files, so it indexes only the names you give. `ArWriter.writeThin(files)` writes a GNU
thin archive (`!<thin>`): headers that name files beside the archive by relative path, each
with its file's size, and no data. For a Debian package, the order and contents of the members are your job.

## cpio

```kotlin
val archive = CpioWriter.write(
    listOf(
        CpioWriter.FileSpec("etc", byteArrayOf()) { mode = 0x41ED }, // directory, 0755
        CpioWriter.FileSpec("etc/config", configBytes),
        CpioWriter.FileSpec("config", "etc/config".encodeToByteArray()) {
            mode = 0xA1FF // symbolic link, 0777; the body is the target
        },
    ),
)
```

The default dialect is newc (`070701`). Pass `CpioWriter.Dialect.CRC` as the second argument
for `070702`, whose checksum is the unsigned sum of the body bytes modulo 2^32 and not a
CRC-32. `CpioWriter.Dialect.ODC` writes POSIX odc (`070707`): octal fields without padding,
which stop sizes at 8 GiB and the inode, mode, ids, link count and device numbers at 262143.
A value past those limits fails the write. Every dialect ends with a `TRAILER!!!` record. Old
binary and compressed output are not written.

The settings are `mode`, `inode`, `uid`, `gid`, `linkCount`, `modificationTime`,
`deviceMajor`, `deviceMinor`, `rdevMajor` and `rdevMinor`. Each must fit an unsigned 32-bit
field, and `mode` holds a Unix file type with its permissions in 16 bits. The default is a
regular file with mode octal `0100644`, one link and zero for the rest.

- Directories and special files have empty bodies.
- A symbolic link's body is its target, which must not be empty or hold NUL.
- Hard links share a device and inode number with `linkCount` above 1. You choose which member
  carries the data, and a group with mixed file types is rejected.
- Empty names, NUL, malformed Unicode and the name `TRAILER!!!` are rejected.

## SquashFS

`SquashfsWriter` (in `archivekodec-squashfs`) writes a SquashFS 4.0 image from `EntrySpec`s, as
`mksquashfs -reproducible` would, which `unsquashfs`, the Linux kernel and `SquashfsReader` read.
It streams to a `RandomAccessSink` (`writeEntries(entries, sink, settings, options)`, returning
the image size) or returns a `ByteArray`:

```kotlin
val image = SquashfsWriter.writeEntries(
    listOf(
        EntrySpec.directory("./") { mode = 0x1ED },
        EntrySpec.file("bin/tool", tool) { mode = 0x1ED },
        EntrySpec.symbolicLink("tool", "bin/tool"),
        EntrySpec("dev/null") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
    ),
    SquashfsWriter.Settings {
        compression = SquashfsWriter.Compression.ZSTD
        compressorOptions = ZstdOptions { level = 19 }
        blockSize = 1 shl 20
    },
)
```

`Settings` chooses the compressor (gzip by default; LZMA, LZO, xz, LZ4 and zstd) and its options
(`DeflateOptions` level, window and strategy; `LzmaOptions` preset and xz branch filters, each
tried per block as `mksquashfs -Xbcj` does; `Lz4Options` level 3 and up for LZ4 HC;
`ZstdOptions` level), the block size (a power of two from 4 KiB to 1 MiB, 128 KiB by default),
the image time (`modificationTime`, 0 by default), and switches for fragments, always-fragments,
duplicate removal, holes, the export table, compression of data, fragments and metadata, and the
4 KiB padding a loop device needs. The compressor's encoder comes from the codec registry,
`ArchiveWriteOptions.codecs` or `SquashfsWriter.METHODS`; a missing one fails with
`ArchiveUnsupportedException` naming its module. LZO is written as `lzo1x_1` blocks.

Directories are sorted by name and the root takes the metadata of an entry named `./`; parent
directories that no entry names get mode 0755, owner 0 and time 0. A hard link shares its
target's inode. Names must be relative, without empty, `.` or `..` components, and each
component at most 256 bytes.

