# Module archivekodec-squashfs

The SquashFS 4 reader, `SquashfsReader`, with gzip, LZMA, xz, LZO, LZ4 and zstd blocks, and the
writer, `SquashfsWriter`, which writes `EntrySpec` lists with any of those compressors and their
options, fragments, duplicate removal, holes, links, devices, FIFOs, sockets, owners and extended
attributes, the same bytes for the same entries. It needs `archivekodec-archive-api`,
`archivekodec-flate`, `archivekodec-lzma`, `archivekodec-fast` and `archivekodec-zstd`.
