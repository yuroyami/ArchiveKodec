# Module archivekodec-cab-wim

The cabinet reader, `CabReader` (stored, MSZIP, Quantum and LZX folders, cabinet sets), and the Windows
Imaging reader, `WimReader` (XPRESS Huffman, LZX and LZMS resources, solid `.esd` resources, alternate
data streams and split `.swm` WIMs), with their writers: `CabWriter` (stored, MSZIP and LZX folders,
cabinet sets) and `WimWriter` (one or more images, uncompressed, XPRESS or LZX chunks, data stored
once per SHA-1, alternate data streams and hard links). Cabinet sets and split WIMs take their other
files from `ArchiveOpenOptions.volumes`. The LZX, XPRESS Huffman and LZNT1 codecs have encoders. It needs `archivekodec-archive-api` and
`archivekodec-flate`.
