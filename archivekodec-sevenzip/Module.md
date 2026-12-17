# Module archivekodec-sevenzip

The 7z reader, `SevenZipReader`, and writer, `SevenZipWriter` and `SevenZipStreamWriter`: solid
folders, LZMA and LZMA2 with the branch, delta and BCJ2 filters, and AES-256 for data and
headers. Other coders (PPMd, bzip2, Deflate, Deflate64) read and write through a registry with
their codec modules.
It needs `archivekodec-archive-api`, `archivekodec-lzma` and `archivekodec-crypto-builtin`.
