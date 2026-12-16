# Module archivekodec-sevenzip

The 7z reader, `SevenZipReader`: solid folders, LZMA and LZMA2 with the branch and delta filters,
and AES-256. Other coders (PPMd, bzip2, DEFLATE) read through a registry with their codec modules.
It needs `archivekodec-archive-api`, `archivekodec-lzma` and `archivekodec-crypto-builtin`.
