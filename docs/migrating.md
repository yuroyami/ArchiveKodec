# Coming from another library

The calls you know, and ours. Every decoding call here applies the default
[limits](limits.md): a 2 GiB output cap, a ratio cap and the decoder memory cap. Pass an
`ArchiveLimits` to change them. The other libraries have no such caps, so a call that worked
on a decompression bomb there fails here with `DecompressionBombException`, which is the point.

## java.util.zip

| java.util.zip | ArchiveKodec |
|---|---|
| `new GZIPOutputStream(out)` and write | `Gzip.compress(bytes)` |
| `new GZIPInputStream(in)` and read | `Gzip.decompress(bytes)` |
| `Deflater(level, true)` (raw) | `ArchiveKodec.deflate.compress(bytes, DeflateOptions { this.level = level })` |
| `Inflater(true)` (raw) | `ArchiveKodec.deflate.decompress(bytes)` |
| `Deflater(level)` and `Inflater()` (zlib) | `Zlib.compress(bytes)`, `Zlib.decompress(bytes)` |
| `new ZipFile(file)`, `entries()`, `getInputStream(entry)` | `ArchiveKodec.open(FileRandomAccessSource(path))`, `entries()`, `read(entry)` |
| `new ZipInputStream(in)`, `getNextEntry()` | `ZipStreamReader(source)`, `next()` |
| `new ZipOutputStream(out)`, `putNextEntry`, write | `ZipWriter.write(listOf(ZipWriter.FileSpec(name, data)))`, or `ZipStreamWriter(sink)` to stream |
| `CRC32`, `Adler32` | `Crc32.of(bytes)`, `Adler32` |
| `ZipException` | `ArchiveFormatException`, a subclass of `ArchiveException` |

`ZipFile` resolves no paths for you, and neither do we: build output paths with
`PathGuard.sanitize`, or let `extractTo` write the files ([Files and extraction](files.md)).
Unlike `ZipFile`, `ZipReader` reads ZIP64, WinZip AES, and the methods of the modules you add:
bzip2, LZMA, zstd, xz, PPMd.

## Apache Commons Compress

| Commons Compress | ArchiveKodec |
|---|---|
| `ArchiveStreamFactory().createArchiveInputStream(in)` | `ArchiveKodec.open(bytes)` or `ArchiveKodec.open(source)`, which also removes a compression layer |
| `CompressorStreamFactory().createCompressorInputStream(in)` | `ArchiveKodec.decompress(bytes)`, which detects gzip, zlib, bzip2, xz, zstd, LZ4 and framed Snappy |
| `TarArchiveInputStream`, `getNextEntry()` | `TarStreamReader(source)`, `next()`, or `TarReader` for random access |
| `TarArchiveOutputStream` | `TarWriter.writeEntries(entries)`, or `TarStreamWriter(sink)` |
| `SevenZFile`, `getNextEntry()` | `SevenZipReader`, through `ArchiveKodec.open` |
| `SevenZOutputFile` | `SevenZipWriter.writeEntries(entries)` |
| `ZipFile` (Commons) | `ZipReader`, through `ArchiveKodec.open` |
| `XZCompressorInputStream`, `BZip2CompressorInputStream`, `ZstdCompressorInputStream` | `ArchiveKodec.xz`, `.bzip2`, `.zstd`, then `decompress(bytes)` |
| `ArchiveEntry.getName()`, `getSize()`, `isDirectory()` | `entry.name`, `entry.size`, `entry.isDirectory` |

Commons Compress needs `xz-java` and `zstd-jni` for some codecs; every codec here is Kotlin,
on every platform. Its zstd and Brotli come from native or separate libraries; ours encode
too. RAR is read here; Commons Compress does not read it.

## pako

| pako | ArchiveKodec on Kotlin/JS |
|---|---|
| `pako.gzip(data)` | `gzip(data)` |
| `pako.ungzip(data)` | `gunzip(data)` |
| `pako.deflate(data)` (zlib) | `zlib(data)` |
| `pako.inflate(data)` (zlib) | `unzlib(data)` |
| `pako.deflateRaw(data)` | `deflate(data)` |
| `pako.inflateRaw(data)` | `inflate(data)` |
| `{ level: 9 }` | `gzip(data, 9)` |

Our functions take and return an `Int8Array`; view a `Uint8Array` as one without a copy
([JavaScript](javascript.md)). pako's `deflate` means zlib; ours means raw DEFLATE, as in
the RFC.

## fflate

| fflate | ArchiveKodec on Kotlin/JS |
|---|---|
| `gzipSync(data)`, `gunzipSync(data)` | `gzip(data)`, `gunzip(data)` |
| `zlibSync`, `unzlibSync` | `zlib`, `unzlib` |
| `deflateSync`, `inflateSync` | `deflate`, `inflate` |
| `zipSync({ "a.txt": data })` | `zip([new ZipMember("a.txt", data)])` |
| `unzipSync(zipData)` | `open(zipData)`, then `archive.entries` and `archive.read(name)` |
| `decompressSync(data)` | `decompressAny(data)` |

`open` reads every format of the library, not only ZIP, and `zip(members, password)` writes
WinZip AES.

## JSZip

| JSZip | ArchiveKodec on Kotlin/JS |
|---|---|
| `const zip = new JSZip(); zip.file("a.txt", data)` | `const members = [new ZipMember("a.txt", data)]` |
| `await zip.generateAsync({ type: "uint8array" })` | `zip(members)` |
| `await JSZip.loadAsync(data)` | `open(data)` |
| `zip.forEach((path, file) => ...)` | `for (const entry of archive.entries)` |
| `await zip.file("a.txt").async("uint8array")` | `archive.read("a.txt")` |

Our calls are synchronous. Run large archives in a web worker so the page stays responsive.

## ZIPFoundation

| ZIPFoundation | ArchiveKodec in Swift |
|---|---|
| `try Archive(url: url, accessMode: .read)` | `try kodec.open(data: Data(contentsOf: url))` |
| `for entry in archive` | `for entry in try reader.entries()` |
| `try archive.extract(entry, consumer: { data in ... })` | `try kodec.read(reader: reader, entry: entry)` |
| `try fileManager.unzipItem(at: source, to: destination)` | `extractTo` from Kotlin; in Swift, read each entry and write it under a checked path |
| `try Archive(url: url, accessMode: .create)`, `addEntry` | `ZipWriter.shared.write(files:)` with `ZipWriter.FileSpec(name:data:)` |

`kodec` is `ArchiveKodec.shared`; see [Swift](swift.md). ZIPFoundation reads and writes ZIP
only; the same reader opens 7z, TAR, RAR and the rest.
