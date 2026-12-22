# Custom codecs and formats

Two immutable registries decide what ArchiveKodec can decode. A `CodecRegistry` maps codec ids
and ZIP method numbers to decoders and encoders, and a `FormatRegistry` maps container formats
to readers. `with` and `plus` return a new registry, so `DEFAULT` and every other registry stay
unchanged. Both have an `EMPTY` registry to build a fixed set from.

## Add or replace a codec

Derive a registry and pass it to the ZIP reader:

```kotlin
fun readWithZstd(zipBytes: ByteArray, zstd: Codec): ByteArray {
    val codecs = Codecs.REGISTRY.with(zstd).withMethod("zip", "93", zstd.id)
    return ZipReader(ByteArrayRandomAccessSource(zipBytes), codecs).use { reader ->
        reader.read(reader.entries().first())
    }
}
```

A registry holds three tables: decoders by id, encoders by id, and methods. A method is the
number or name an archive format gives to a compression, such as ZIP's 93. `withMethod` binds a
method to a codec id. A codec with the id of a built-in one replaces it in every method bound to
that id, so `Codecs.REGISTRY.with(myDeflate)` changes ZIP method 8 when `myDeflate.id` equals
`CodecId.DEFLATE`. The `ArchiveKodec` and `Codecs` lookups always use `Codecs.REGISTRY`.

`with` registers both halves of a `Codec`. A reader needs only the decoding half, so a decoder
alone can be registered with `withDecoder`, and an encoder with `withEncoder`:

```kotlin
val codecs = ZipReader.METHODS.withDecoder(myZstdDecoder).withMethod("zip", "93", myZstdDecoder.id)
```

A `ZipReader` made without a registry decodes ZIP's own methods only: STORE, DEFLATE and
Deflate64, which are `ZipReader.METHODS`. Pass `Codecs.REGISTRY` to read bzip2, LZMA, zstd,
xz and PPMd members too. `ArchiveKodec.open` does that when `ArchiveOpenOptions.codecs` is null.
A consumer that reads only ZIP through `ZipReader` then keeps no other codec.

Some methods carry the format's own framing: ZIP's LZMA (14) has its own header, and a 7z coder
comes with properties and a size. A `MethodDecoder` decodes one wire method of one format, and
`withMethod` binds it. The readers resolve ZIP methods by number, 7z coders by their id in
lowercase hex and SquashFS compressors by number:

```kotlin
val codecs = Codecs.REGISTRY.withMethod("7z", "030101", myLzmaCoder)
val reader = SevenZipReader(source, ArchiveOpenOptions { this.codecs = codecs })
```

A `SevenZipReader` made without a registry decodes 7z's own coders only: Copy, LZMA, LZMA2, the
branch filters, Delta and AES (`SevenZipReader.METHODS`). Writers bind encoders the same way,
with `withMethodEncoder` and a `MethodEncoder`: `SevenZipWriter` looks a coder up in
`SevenZipWriteOptions.codecs` and then in `SevenZipWriter.METHODS` (LZMA, LZMA2, Delta and the
branch filters).

A custom codec must follow the payload framing of its ZIP method, keep its id stable and
apply the limits that it is given. The reader decrypts and authenticates an encrypted entry
before the codec sees it, and checks the output size and CRC-32 afterwards. A registry does
not change the sniffer and does not add a method to `ZipWriter`.

An entry whose ZIP method has no codec reports `CodecId("zip-method-N")`, for example
`zip-method-11`, or the built-in name of a method the registry leaves out, such as `bzip2`. Its
read throws `ArchiveUnsupportedException`, which names the method. `entry.zipMethod` keeps the
method number.

## Implement the interfaces

You can call `Codec` and `ArchiveReader` freely: calling them is stable. A minor release can
add members to them, with defaults where it can, so an implementation may need source changes.
A Kotlin implementation must opt in, or the compiler reports an error:

```kotlin
@OptIn(ArchiveKodecImplementationApi::class)
class ZstdCodec : Codec { /* ... */ }
```

Java and Swift do not check Kotlin opt-in markers, but the same caveat applies.
`RandomAccessSource` carries no marker, so implement it freely.

## The service-provider interface

The modules share a set of declarations marked `@ArchiveKodecSpi`, in and around the package
`io.github.yuroyami.archivekodec.spi`: method tables, the decoders' output windows, the
registrars' helpers. `MethodDecoder` and `MethodEncoder` themselves are stable API whose
implementation needs `@OptIn(ArchiveKodecImplementationApi::class)`, as [API stability](api-stability.md)
describes. A third-party codec may use them after
`@OptIn(ArchiveKodecSpi::class)`. They are stable within a major version, but only for modules
of the same release: build against one ArchiveKodec version and use the BOM, so every module
resolves to it. Each built-in registrar (`FlateCodecs.register` and the others) checks
`SpiVersion` when it runs and fails, naming both versions, if its module was built for another
`archivekodec-base`. A registrar of your own can do the same:

```kotlin
@OptIn(ArchiveKodecSpi::class)
fun register(registry: CodecRegistry): CodecRegistry =
    SpiVersion.checked("my-codecs", SpiVersion.CURRENT, registry).with(MyCodec)
```

## Add a container format

`ArchiveFormat` is an open value, so `ArchiveFormat("erofs")` names a custom format. Its `id`
is lowercase ASCII. A `FormatSpec` pairs that id with a detector and a reader factory. Each
built-in reader has its own descriptor, such as `TarReader.FORMAT` and `ZipReader.FORMAT`:

```kotlin
val erofs = FormatSpec(
    id = "erofs",
    matches = { source -> // the EROFS superblock magic sits 1024 bytes in
        source.size >= 1028 && source.readFully(1024, 4)
            .contentEquals(byteArrayOf(0xE2.toByte(), 0xE1.toByte(), 0xF5.toByte(), 0xE0.toByte()))
    },
    open = { source, options -> MyErofsReader(source, options) },
)
val formats = Formats.REGISTRY.with(erofs)
val reader = ArchiveKodec.open(bytes, formats, options = ArchiveOpenOptions { limits = myLimits })
```

`MyErofsReader` is your implementation, and its `format` must use the same id. The rules for
the parts:

- The detector can read at any offset, for example ISO 9660's signature at 32769, so check the
  size before a read. It must not close or keep the source. An exception from it propagates,
  and `false` moves on to the next descriptor.
- The factory gets the limits, the name decoder and the codec registry through
  `ArchiveOpenOptions`, and must apply the limits that fit its format. A `null` name decoder
  means each built-in reader's default.
- Closing the returned reader must close the source. A factory that fails must leave the
  source open for the caller.

The newest descriptor runs first and replaces an older one with the same id, so order is
precedence. `FormatSpec.byHeader` takes a detector that receives the first 512 bytes, which
the registry reads once for all such detectors. When no descriptor matches, `open` runs each
descriptor's fallback probe: `ZipReader.FORMAT` has the ZIP footer search, which finds a ZIP
that starts with other data. `FormatRegistry.detect` runs both stages, and `sniff` the first.

A registry of chosen formats runs only their probes. This one opens TAR and ZIP, and never
looks at the input as anything else:

```kotlin
val formats = FormatRegistry.of(TarReader.FORMAT, ZipReader.FORMAT)
```

An explicit id skips all detection:

```kotlin
ArchiveKodec.sniff(bytes, formats)
ArchiveKodec.open(bytes, formats, format = "erofs", options = options)
```

`open` removes one compression layer: gzip, bzip2, xz, lzip, Unix compress, lzop, zstd, LZ4 or
framed Snappy, each described by `FormatSpec.layer`. It decodes the layer with the decoder in
`ArchiveOpenOptions.codecs` when that registry has one, or else the built-in one, and applies
the same registry and options to the archive inside it.

## Build entries

`ArchiveEntry` has no public source position, so a custom reader keeps its own locators, for
example in a list next to its listing. Build an entry with the three-argument constructor and
set the rest through the builder:

```kotlin
ArchiveEntry("dir/file.txt", size = 3, isDirectory = false) {
    lastModifiedEpochSeconds = 1_700_000_000
    crc32 = 0x352441C2
}
```

`entry.copy { name = "renamed" }` gives an independent copy. New metadata arrives as builder
properties, so these signatures stay fixed.
