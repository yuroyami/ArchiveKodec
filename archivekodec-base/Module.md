# Module archivekodec-base

The shared core of ArchiveKodec, which every other module depends on: the `Codec`, `Decoder`,
`Encoder` and `MethodDecoder` contracts, `CodecRegistry`, `ByteSource` and `ByteSink`, the
checksums, `ArchiveLimits` and `PathGuard`, the `CryptoProvider` API and the exception types.

Declarations marked `InternalArchiveKodecApi` are public only so that ArchiveKodec's modules can
share them. They carry no compatibility promise.
