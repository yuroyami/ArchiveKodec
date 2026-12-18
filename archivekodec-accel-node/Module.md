# Module archivekodec-accel-node

DEFLATE, zlib, gzip and brotli through the zlib that ships inside Node.js. It runs on the JS
target only and depends on the core's `archivekodec-flate` and on `archivekodec-brotli-encoder`.

`NodeCodecs.DEFLATE`, `ZLIB`, `GZIP` and `BROTLI` are the pure codecs of the same ids with the
whole-array calls handed to Node:

- `decompress(data, limits)` lets Node decode up to what the `ArchiveLimits` allow. Node's
  result is used only when it read the whole input. Otherwise (trailing bytes, an error, the
  cap reached) the pure codec decodes the input, so the output and every error, limit errors
  included, are the pure codec's.
- `compress` with no options or a plain level goes to Node's encoder. The bytes are Node's, not
  the pure encoder's, and every decoder reads them. Other options go to the pure encoder.

Streaming calls stay with the pure codecs, and outside Node (browsers, Deno without the Node
API) every call does. `NodeCodecs.register(registry)` puts the four codecs in a registry in
place of its own:

```kotlin
val codecs = NodeCodecs.register(Codecs.REGISTRY)
```
