# Module archivekodec-xar

The XAR reader and writer, `XarReader` and `XarWriter`, for `.xar` archives and macOS `.pkg`
installers: the XML table of contents, gzip, bzip2, xz, LZMA and LZFSE heap data (all but LZMA
written too), SHA-1, SHA-256 and MD5 checksums, links, devices, owners, times and extended
attributes. It needs `archivekodec-archive-api`, `archivekodec-flate`, `archivekodec-bzip2`,
`archivekodec-lzma` and `archivekodec-lzfse`.
