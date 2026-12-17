# Module archivekodec-rar

The RAR reader, `RarReader`: RAR4 and RAR5 containers and volume sets (through a
`VolumeResolver`), RAR 1.5, 2.0 (with its multimedia compression) and 2.9 compression with
PPMd and the filter VM, RAR5 compression, and RAR 3.x (AES-128) and RAR5 (AES-256) encryption of
file data and headers, with the password from `ArchiveOpenOptions.password`. CRC-32 and RAR5's
BLAKE2sp hashes are checked. It needs
`archivekodec-archive-api`, `archivekodec-ppmd` and `archivekodec-crypto-builtin`.
