# JavaScript and TypeScript

The Kotlin/JS build is also an ES module for plain JavaScript and TypeScript, with a generated
`.d.mts`. It exports a small surface of types that JavaScript has: bytes are
`Uint8Array`, sizes are numbers, and a failure throws an `Error` with a message and,
for a failure of the data, a `kind` such as `"format"`, `"limit"` or `"password"`
([the list](facades.md#failures)). The
Kotlin API is not exported as it is, because Kotlin collections, `Long` and interface default
arguments have no JavaScript form.

## Install

The module is on npm from 1.0.0-beta01. Pre-releases are under the `next` tag:

```bash
npm install archivekodec@next
```

## Build the module

To build it yourself, from a clone of the repository:

```bash
python3 scripts/js_package.py
```

The module lands in `archivekodec/build/dist/js/productionLibrary/`, with a `package.json`, so
you can install it from that folder.

## Use it

```js
import { gzip, gunzip, open, zip, ZipMember } from "archivekodec";

const bytes = new TextEncoder().encode("hello"); // a Uint8Array, as a Node Buffer is too

const packed = gzip(bytes);              // level 6; gzip(bytes, 9) for smaller output
const unpacked = gunzip(packed);         // at most 2 GiB; gunzip(packed, maxBytes) for less

const archive = open(zip([new ZipMember("notes/a.txt", bytes)]));
for (const entry of archive.entries) {
    console.log(entry.name, entry.size, entry.isDirectory);
}
const data = archive.read("notes/a.txt"); // or archive.readAt(entry.index)
archive.close();
```

## Exports

| Export | What it does |
| --- | --- |
| `gzip`/`gunzip`, `deflate`/`inflate`, `zlib`/`unzlib`, `lz4`/`unlz4` | One codec each. A compressor takes an optional `level`, and a decompressor takes an optional `maxBytes` |
| `compress(codec, data, level?)`, `decompress(codec, data, maxBytes?)` | Any codec by id. `codecs()` lists the ids. Each codec has its own levels, such as 0 to 12 for gzip and -7 to 22 for zstd. A level throws for a codec without levels |
| `decompressAny(data, maxBytes?)` | Detects the compressed format, like `ArchiveKodec.decompress` |
| `sniff(data)` | The format id that the bytes start with, such as `"zip"`, or `"unknown"` |
| `open(data, format?, password?, maxBytes?)` | An `Archive` over any readable format. `format` skips detection. `password` opens ZipCrypto, WinZip AES and 7z AES |
| `Archive` | `format`, `entries` (an array of `Entry`), `read(name)`, `readAt(index)` and `close()` |
| `Entry` | `index`, `name`, `size`, `compressedSize`, `isDirectory`, `isEncrypted`, `isSymbolicLink`, `isHardLink`, `linkTarget`, `lastModified` (milliseconds, for `new Date`), `crc32`, `unixMode`, `codec` and `comment` |
| `zip(members, password?, keyBits?)`, `ZipMember(name, data)` | Writes a ZIP with DEFLATE. With a `password`, each file is encrypted with WinZip AES under a 128-, 192- or 256-bit key (256 by default) |
| `version()` | The library version |

Every decoding call uses the default [limits](limits.md), with the output cap set by
`maxBytes`. Decryption runs on the calling thread, so open large encrypted archives in a web
worker. [Encrypted archives](encryption.md) has the details. Entry names are stored names and not safe paths, so check them as
[Entry names and Zip-Slip](entry-names.md) describes before you write files.

The `wasmJs` build exports nothing. Kotlin/Wasm can export only top-level functions over
numbers, so JavaScript callers use the JS build.

`python3 integration-tests/js-consumer/run.py` runs a plain JavaScript file and a `--strict`
TypeScript file against the built module.

## Subpaths

The root module (`archivekodec`) pulls in every format. An app that needs one codec or one
archive format imports its subpath instead, and a bundler then includes only that module's
code and one shared Kotlin runtime:

```js
import { compress, decompress } from "archivekodec/zstd";
import * as zip from "archivekodec/zip";

const packed = compress(data);
const archive = zip.open(bytes, null, 64 * 1024 * 1024);
```

| Subpath | Exports |
| --- | --- |
| `archivekodec/gzip`, `/zlib`, `/deflate`, `/zstd`, `/brotli`, `/bzip2`, `/xz`, `/lzma`, `/lz4` | `compress(data, level?)`, `decompress(data, maxBytes?)`. `/brotli` has levels 0 and 1; the root module has 0 to 11 |
| `archivekodec/snappy` | `compress(data)`, `decompress(data, maxBytes?)`, in the framed format |
| `archivekodec/zip` | `open(data, password?, maxBytes?)`, `write(members, password?, keyBits?)`, `Archive`, `Entry`, `ZipMember` |
| `archivekodec/7z` | `open(data, password?, maxBytes?)`, `write(members)` (solid LZMA2), `Archive`, `Entry`, `ZipMember` |
| `archivekodec/tar` | `open(data, maxBytes?)`, `write(members)`, `Archive`, `Entry`, `ZipMember` |

The archive subpaths read the methods their module holds: ZIP's STORE, DEFLATE and Deflate64,
and 7z's LZMA, LZMA2, BCJ filters and Delta. A ZIP with zstd members, or a 7z with PPMd, needs
the root `open`. A `.tar.gz` is a gzip member: decompress it with `archivekodec/gzip` first.

Bundled with esbuild, `archivekodec/zlib` alone is about a seventh of the root module, and
`integration-tests/npm-bundles/run.py` checks in CI that it holds no ZIP or zstd code and that
two subpaths share one runtime.

## Node's zlib from Kotlin/JS

Kotlin/JS code that runs in Node.js can hand DEFLATE, zlib, gzip and brotli to the zlib that
ships with Node through the optional `archivekodec-accel-node` module:

```kotlin
val codecs = NodeCodecs.register(Codecs.REGISTRY)
```

Whole-array decoding goes to Node and falls back to the pure codec whenever Node did not read
the whole input or failed, so results, errors and [limits](limits.md) are those of the pure
codecs. Plain-level encoding goes to Node too, which writes Node's bytes rather than the pure
encoder's. In a browser, or a Node older than 20.16, every call stays with the pure codecs.
