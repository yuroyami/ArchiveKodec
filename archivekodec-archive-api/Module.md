# Module archivekodec-archive-api

The archive reader contract: `ArchiveReader`, `ArchiveEntry`, `RandomAccessSource`,
`ArchiveOpenOptions`, and the format descriptors (`FormatSpec`) and registries
(`FormatRegistry`) that detection runs. It names no format: each format module brings its own
descriptor, such as `TarReader.FORMAT`.
