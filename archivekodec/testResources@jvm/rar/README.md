# RAR volumes, encryption and old-method archives

Third-party RAR archives used unmodified (RAR itself is not used by this project). `RarFixturesTest`
reads every member and checks its size and CRC-32 against what 7-Zip 23.01 or unar 1.10.1 extract
(see the table in that test); members neither tool reads are checked against the same content in
another fixture.

## `libarchive/`

From libarchive's test suite (`libarchive/test/test_read_format_*.rar.uu`, uudecoded, the
`test_read_format_` prefix dropped) at libarchive commit 677358b49bbf. BSD-2-Clause, Copyright (c)
2003-2018 Tim Kientzle and the libarchive contributors; see NOTICE.

| File | Contents |
|---|---|
| `rar4_encrypted.rar`, `rar4_solid_encrypted.rar` | RAR 3.x AES-128 file data, password `password` (`d.txt` in the non-solid one uses another password) |
| `rar4_encrypted_filenames.rar`, `rar4_solid_encrypted_filenames.rar` | RAR 3.x encrypted headers (`-hp`), password `password` |
| `rar5_encrypted.rar`, `rar5_solid_encrypted.rar` | RAR5 AES-256 file data, password `password` (`d.txt` in the non-solid one uses another password) |
| `rar5_encrypted_filenames.rar`, `rar5_solid_encrypted_filenames.rar` | RAR5 encrypted headers, password `password` |
| `rar_encryption_data.rar`, `rar_encryption_header.rar` | RAR 3.x file data and header encryption, password `12345678` |
| `rar5_multiarchive_solid.part01.rar` to `part04` | a solid RAR5 set of four volumes with members split across them |

## `sharpcompress/`

From SharpCompress (`tests/TestArchives/Archives`) at commit 70fef85ce055. MIT, Copyright (c)
2014 Adam Hathcock; see NOTICE. All hold `exe/test.exe` (45056 bytes), `jpg/test.jpg` (40372
bytes) and a 15498-byte text file (`тест.txt`, or `TECT.TXT` in the RAR 1.5 one).

| File | Contents |
|---|---|
| `Rar15.rar` | RAR 1.5 compression |
| `Rar2.rar` | RAR 2.0 compression |
| `Rar2.multi.rar`, `.r00` to `.r05` | RAR 2.0, seven volumes in the old `.rar`/`.r00` naming |
| `Rar.EncryptedParts.part01.rar` to `part06` | RAR 3.x, six volumes, encrypted headers and data, password `test` |

## `rarfile/`

From the Python rarfile module (`test/files`) at commit d2f7df6fc843. ISC, Copyright (c)
2005-2026 Marko Kreen; see NOTICE. Password `password` throughout.

| File | Contents |
|---|---|
| `rar15-comment.rar` | RAR 1.5 with archive and file comments |
| `rar3-comment-psw.rar`, `rar3-comment-hpsw.rar` | RAR 3.x encrypted data and encrypted headers, with comments (empty members) |
| `rar5-psw.rar`, `rar5-hpsw.rar` | RAR5 encrypted data and encrypted headers |
| `rar5-psw-blake.rar` | RAR5 encrypted data with BLAKE2sp checksums (not verified) |
