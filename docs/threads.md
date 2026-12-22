# Threads and ownership

Which objects threads may share, and who closes what. The KDoc of each type says the same.

## Share freely

These hold no mutable state. Any number of threads may use one at once.

- **Codecs**: every built-in `Codec`, `Decoder` and `Encoder` (`DeflateCodec`, the objects in
  `Codecs`, the registrars' codecs). Each call keeps its state on its own stack.
  `archivekodec-parallel` relies on this.
- **Facades and writer objects**: `ArchiveKodec`, `Gzip`, `Zlib`, `ZipWriter`, `TarWriter`,
  `SevenZipWriter` and the other writers' whole-archive functions.
- **Immutable values**: `CodecRegistry`, `FormatRegistry`, `ArchiveLimits`,
  `ArchiveOpenOptions`, the write options, `ExtractOptions`, `ArchiveEntry` once a reader
  has listed it, `EntrySpec`, `CodecId`, `ArchiveFormat`.
- **The built-in crypto providers**, `BuiltInCryptoProvider` and `KotlinCryptoProvider`. A custom `CryptoProvider` shared
  between readers on different threads must be thread-safe too.

## One thread at a time

These are mutable. Keep each on one thread, or serialize every call on it, `close` included.

- **Readers**: `ArchiveReader` and every built-in reader, even over a thread-safe source.
  To read one archive on several threads, open one reader per thread over its own source, or
  use `ParallelArchives.read`, which decodes an in-memory archive's entries at once.
- **Stream readers and writers**: `ZipStreamReader`, `ZipStreamWriter`, `TarStreamReader`,
  `TarStreamWriter`, `SevenZipStreamWriter`, the cpio and ar ones, and every `EncoderSession`. Each is single
  use: once it fails, it throws that failure again.
- **Sources and sinks**: `RandomAccessSource` and `RandomAccessSink` implementations,
  `FileRandomAccessSource`, `FileRandomAccessSink`, `ConcatenatedSource`, unless one says
  otherwise.
- **Accumulators**: `Checksum` instances (CRC-32, xxHash, SHA), `ExtractionBudget`,
  `ByteArrayBuilder`.
- **Builders**: every `Builder` (`ArchiveLimits.Builder`, `ArchiveEntry.Builder`, `EntrySpec`'s),
  until `build()` takes its snapshot.
- **Staged writes**: `StagedArchiveWrite` encodes different pieces on different threads at
  once, but `assemble()` must follow them all, after the threads are joined.

## Who closes what

- A **built-in reader owns the source** you give it. Close the reader, and it closes the
  source; close it after a failed listing or read too. Do not give one source to two readers,
  and do not close a source while its reader is in use. `ArchiveKodec.open(bytes)` and the
  other byte-array entry points own nothing that needs closing, but closing is still correct.
- A **stream reader or writer** does not close the `ByteSource` or `ByteSink` it was given,
  unless its KDoc says so: they remain yours.
- `extract` closes **each sink** it opened when its entry is done or fails. `extractTo` closes
  every file it creates.
- An **`ArchiveEntry`** stays valid after its reader closes, but reading it needs the reader
  open.
- **Passwords**: `ZipEncryption` copies the `CharArray` you pass, so you may clear yours
  afterwards. A reader asks its `ArchivePasswordProvider` when it needs a password;
  `PromptedPasswords` forgets each answer after its entry.

## Coroutines

`extract`, `extractTo`, `archive`, `ParallelCodecs` and `ParallelArchives` are suspending and
check for cancellation. They move to a dispatcher of their own, so you may call them from the
main thread: the file functions to the IO dispatcher, the parallel ones to
`Dispatchers.Default`. Each takes a `dispatcher` parameter. The rest of the library is
blocking: call it on `Dispatchers.IO` or `Dispatchers.Default` from a coroutine, as for any
blocking work.
