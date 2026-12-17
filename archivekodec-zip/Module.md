# Module archivekodec-zip

ZIP: `ZipReader`, the forward `ZipStreamReader`, and the `ZipWriter` and `ZipStreamWriter`
writers, with ZIP64, ZipCrypto and WinZip AES. Stored and DEFLATE entries need nothing more, nor do
the legacy methods Shrink, Reduce and Implode, which this module decodes itself; other
methods read through `ZipReader.METHODS` or a registry with their codec modules. It needs
`archivekodec-archive-api`, `archivekodec-flate` and `archivekodec-crypto-builtin`.
