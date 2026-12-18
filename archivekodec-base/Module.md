# Module archivekodec-base

The shared core of ArchiveKodec, which every other module depends on: the `Codec`, `Decoder`,
`Encoder` and `MethodDecoder` contracts, `CodecRegistry`, `ByteSource` and `ByteSink`, the
checksums, `ArchiveLimits` and `PathGuard`, the `CryptoProvider` API and the exception types.

Declarations marked `ArchiveKodecSpi` (package `io.github.yuroyami.archivekodec.spi`) are the
service-provider interface the modules share with each other. They are stable within a major
version for modules of the same release; see `docs/api-stability.md`.
