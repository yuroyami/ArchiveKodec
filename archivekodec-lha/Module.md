# Module archivekodec-lha

The LHA/LZH reader, `LhaReader`, for `.lzh`, `.lha` and LArc `.lzs` archives: `-lh0-` to
`-lh7-` except `-lh2-` and `-lh3-`, `-lhx-`, `-lk7-`, `-lzs-`, `-lz4-`, `-lz5-` and `-pm0-`
members, directories and symbolic links, header levels 0 to 3, CRC-16 checks. It needs only
`archivekodec-archive-api`. Its decoders are ported from lhasa (ISC).
