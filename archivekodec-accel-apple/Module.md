# Module archivekodec-accel-apple

DEFLATE, zlib and gzip through the libz that ships with every Apple OS. It builds for the Apple
targets only (iOS, macOS, tvOS, watchOS) and depends on the core's `archivekodec-flate`. Nothing
native is bundled: Kotlin/Native's `platform.zlib` links the system's `libz.dylib`.

`AppleCodecs.DEFLATE`, `ZLIB` and `GZIP` are the pure codecs of the same ids with the
whole-array calls handed to libz:

- `decompress(data, limits)` lets libz decode up to what the `ArchiveLimits` allow. libz's
  result is used only when it reached the end of the stream (of every gzip member) and read the
  whole input. Otherwise (trailing bytes, an error, a preset dictionary, the cap passed) the pure
  codec decodes the input, so the output and every error, limit errors included, are the pure
  codec's.
- `compress` with no options or a plain level 0 to 9 goes to libz's encoder. The bytes are
  libz's, not the pure encoder's, and every decoder reads them. Other options go to the pure
  encoder.

Streaming calls stay with the pure codecs. `AppleCodecs.register(registry)` puts the three
codecs in a registry in place of its own:

```kotlin
val codecs = AppleCodecs.register(Codecs.REGISTRY)
```

The Compression framework's codecs (LZFSE, LZ4, LZMA) are not here yet: binding them needs a Mac.
