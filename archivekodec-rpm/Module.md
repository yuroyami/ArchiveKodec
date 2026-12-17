# Module archivekodec-rpm

The RPM package reader, `RpmReader`, for `.rpm` and `.src.rpm` packages: the lead, signature and
main headers, the file list from the header, and the cpio payload compressed with gzip, bzip2,
xz, LZMA or zstd, or stored, including the stripped cpio of packages with files of 4 GiB or more.
It checks the header's SHA-256 or SHA-1 and the files' MD5, SHA-1 or SHA-256 digests. It needs
`archivekodec-archive-api`, `archivekodec-unix` (cpio), `archivekodec-flate`,
`archivekodec-bzip2`, `archivekodec-lzma` and `archivekodec-zstd`.

`RpmWriter` writes binary packages as rpmbuild 4.18 lays them out: the lead, the signature
header with the main header's digests, the main header with the package's fields, dependencies
and file list, and the cpio payload compressed with gzip, bzip2, xz or zstd, or stored. `rpm -K`,
`rpm -qlvp` and `rpm2cpio` read them.
