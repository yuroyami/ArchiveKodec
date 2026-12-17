# Module archivekodec-dmg

The Apple disk image reader, `DmgReader`, for UDIF `.dmg` images: zero, raw, ADC, zlib, bzip2,
LZFSE and LZMA chunks, with the files of an HFS+ or HFSX partition listed and read through them,
or else each partition as a raw image. `HfsReader` reads plain HFS+ and HFSX volume images, also
in an HFS wrapper: data forks, resource forks as `file:rsrc` streams, hard and symbolic links,
extended attributes, and files compressed with `decmpfs` (zlib, LZVN and LZFSE). APFS is not
read. It needs `archivekodec-archive-api`, `archivekodec-flate`, `archivekodec-bzip2`,
`archivekodec-lzma` and `archivekodec-lzfse`.

`HfsWriter` writes HFS+ and HFSX volume images: folders, files, resource forks, hard and
symbolic links, devices, modes, owners, dates and inline extended attributes, with names
decomposed and ordered as macOS does. `fsck.hfsplus` accepts them and 7-Zip extracts them.
`DmgWriter` puts such a volume, or any raw image, in a UDIF disk image of zlib, bzip2, LZFSE or
uncompressed chunks, in a GUID partition table or alone, as `hdiutil create` does.
