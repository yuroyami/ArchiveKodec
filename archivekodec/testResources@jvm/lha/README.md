# LHA test archives

LHA, LArc and PMarc archives from lhasa's test suite (`test/archives/`), at lhasa commit
75ed83559f23e9538e0045c62f53f77ab03d03d6. ISC License, Copyright (c) 2011-2025 Simon Howard; see
NOTICE. Used unmodified, renamed `<directory>-<file>` (`generated/lzs/lzs.lzs` is `generated-lzs.lzs`);
the directory names the tool that wrote each one (lhasa's `test/archives/README.md` lists them).

`expected.tsv` holds what lhasa 0.4.0's `lha x` extracts from each archive.

The PMarc archives are `pmarc124-*` (PMarc v1.24 for CP/M: `-pm1-`) and `pmarc2-*` (PMARC2 for
MSX-DOS: `-pm0-`, and `-pm2-` in `pm2.pma` and `comment.pma`). lhasa's `pmarc124/mtcd.pma` is not
included: lhasa keeps it as fair use, not under its license.
