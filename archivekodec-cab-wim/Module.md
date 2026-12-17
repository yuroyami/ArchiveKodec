# Module archivekodec-cab-wim

The cabinet reader, `CabReader` (stored, MSZIP, Quantum and LZX folders, cabinet sets), and the Windows
Imaging reader, `WimReader` (XPRESS Huffman, LZX and LZMS resources, solid `.esd` resources, alternate
data streams and split `.swm` WIMs). Cabinet sets and split WIMs take their other files from
`ArchiveOpenOptions.volumes`. It needs `archivekodec-archive-api` and
`archivekodec-flate`.
