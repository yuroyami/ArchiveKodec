# Module archivekodec-lha

The LHA/LZH reader, `LhaReader`, for `.lzh`, `.lha` and LArc `.lzs` archives: `-lh0-` to
`-lh7-` except `-lh3-`, `-lhx-`, `-lk7-`, `-lzs-`, `-lz4-`, `-lz5-` and PMarc's `-pm0-`, `-pm1-`
and `-pm2-` members, directories and symbolic links, header levels 0 to 3, CRC-16 checks. It needs only
`archivekodec-archive-api`. Its decoders are ported from lhasa (ISC),
but for `-lh2-`, ported from compcol (MIT).

`LhaWriter` writes `.lzh` archives as LHa for UNIX does: `-lh5-` (the default), `-lh6-`, `-lh7-`
and stored members, header levels 2 (the default), 1 and 0 with the Unix extensions,
directories, symbolic links, modes, owners and times. Its encoder (LZ77 with blocks of static
Huffman codes) is written anew, from the format as lhasa's decoder reads it.
