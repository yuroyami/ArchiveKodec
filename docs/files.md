# Files and extraction

The core never touches the file system, which lets it build for every Kotlin target.
`archivekodec-io` adds a file source, a suspending `extract` call and adapters for
kotlinx-io. It depends on kotlinx-io and kotlinx-coroutines, and exports both to your
project.

```kotlin
dependencies {
    implementation("io.github.yuroyami:archivekodec-io:1.0.0-beta01")
}
```

## Open a file

`FileRandomAccessSource` opens a file read-only and reads it on demand, so a large ZIP, TAR, 7z
or other seekable archive is listed and read without loading it. A `.tar.gz` or
`.tar.xz` is read forward through its decoder, as [Reading](reading.md) explains:

```kotlin
val source = FileRandomAccessSource("/data/backup.zip")
val reader = try { ArchiveKodec.open(source) } catch (e: Throwable) { source.close(); throw e }
reader.use {
    val entries = reader.entries()          // reads only the central directory
    val one = reader.read(entries.first())  // reads only that member
}
```

The reader owns the source and closes it. When `open` throws there is no reader, so the
source is still yours to close, as above; otherwise a file that is not an archive leaves its
handle open. Small reads go through a cache of four 64 KiB
pages, and larger reads go straight to the file. The size is read once at opening, so do not
change the file while it is open.

| Platform | File API |
| --- | --- |
| JVM and Android | `RandomAccessFile` |
| Apple, Linux and Android native | POSIX `pread` |
| Windows | `ReadFile` |
| Kotlin/JS on Node | Node's `fs` |
| Kotlin/Wasm on Node 20.16 or later | Node's `fs` |
| Browsers and WASI | None. The constructor throws `ArchiveUnsupportedException` |

An Android content URI and any other source without a path needs your own
`RandomAccessSource`.

## Extract entries

`extract` writes a chosen set of entries to sinks. It reports progress and stops when its
coroutine is cancelled:

```kotlin
val passwords = PromptedPasswords { name -> askUser("Password for $name") } // a suspending prompt
val options = ArchiveOpenOptions { password = passwords }
val source = FileRandomAccessSource(path)
val reader = try { ArchiveKodec.open(source, options) } catch (e: Throwable) { source.close(); throw e }
reader.use {
    val wanted = reader.entries().filter { it.name.startsWith("docs/") }
    reader.extract(wanted, progress = { done, total -> bar.update(done, total) }, passwords = passwords) { entry ->
        val target = Path(outDir, PathGuard.sanitize(entry.name))
        target.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(target)
    }
}
```

- Entries are extracted in listing order, whatever order you pass them in. A solid block (a
  7z folder, a cabinet folder or a solid RAR5 stream) is then decoded once for all its
  entries.
- Directories are skipped, and each sink is closed after its entry.
- Cancellation is checked between entries and before each write of about 1 MiB of an entry
  that streams, so a large ZIP member stops promptly. Other entries are read whole and then
  written.
- `extract` creates no files by itself. Join names with `PathGuard.sanitize`, as
  [Entry names and Zip-Slip](entry-names.md) explains, or let `extractTo` create them.

`PromptedPasswords` asks for a password before each encrypted entry. Pass the same object to
the reader and to `extract`. A `null` answer leaves the entry without a password, so its read
fails with `ArchivePasswordException`. The prompt runs once for each encrypted entry, so
remember an answer inside it to reuse one password for a whole archive.

### Links

Symbolic links are skipped by default, because a link to `../..` followed by a file inside it
is the classic way out of an extraction folder. Pass `onLink` to get each link with its
target, and check the target with `PathGuard.resolveLink(entry.name, target)` before you create
anything. Hard links are written as ordinary files with the data of the member they name.

## Extract into a folder

`extractTo` writes entries into a folder that exists, and nothing outside it:

```kotlin
reader.use {
    val result = reader.extractTo(outDir, ExtractOptions { collisions = NameCollision.RENAME })
    for (file in result.written) println("${file.entry.name} -> ${file.path}")
}
```

It is the safe choice for an archive you did not make:

- Every name passes `PathGuard.sanitize`, and each part of a name may be at most 255 bytes.
  All names are checked before the first folder is made.
- Files are created new. A name that is taken, by an earlier entry or a file already in the
  folder, fails with `ArchivePathException`, or is skipped, renamed to `name (1).ext` or replaced,
  by `collisions`. `NameCollision.REPLACE` writes the new file under a temporary name and then
  moves it over the old one, so a stopped extraction never leaves half a file under a real name. The file system itself reports a taken name, so names that differ only on it
  (`README` and `readme` on a case-insensitive disk, two Unicode forms of one name on macOS)
  are caught the same way.
- No symbolic link inside the folder is followed. A folder on the way that is a link, or a
  link in a file's place, fails, whoever made it.
- Symbolic links are skipped unless `symbolicLinks = true`. They are then created after every
  file, only if `PathGuard.resolveLink` keeps them inside the folder, with the target rewritten
  to the path it resolves to. A link cannot redirect a later write, because nothing is
  written after the links.
- Hard links are written as copies. Devices, FIFOs and sockets are never created.
- Files and folders get the permission bits (`0777`, less the umask) and modification times of
  their entries, as with `tar` and `unzip`. Turn that off with `restorePermissions = false` and
  `restoreTimes = false`. Setuid, setgid and sticky bits are never set.
- All entries together may write 16 GiB. Change that with `maxTotalBytes`.
- `portableNames = true` refuses names that Windows cannot create (`CON`, `a:b`, a trailing
  dot) on every platform, so an archive extracts the same way everywhere; `escapeNames = true`
  writes them as `PortableNames.escape` gives instead. On Windows these rules always apply.

| Platform | How files are created |
|---|---|
| Apple, Linux and Android native | `openat` with `O_NOFOLLOW`, one folder at a time, and `O_EXCL` |
| JVM, and Android 8 or later | `java.nio.file` with `NOFOLLOW_LINKS` and `CREATE_NEW` |
| Windows | `CREATE_NEW`, with reparse points (links and junctions) refused. Links are not created |
| Kotlin/JS on Node | `lstat` on each folder and the `wx` flag |
| Browsers, Wasm, and Android before 8 | None: `ArchiveUnsupportedException` |

With `openat`, another process changing the folder while the extraction runs cannot redirect
a write. Elsewhere each folder is checked before it is used, so such a race is outside what
`extractTo` guards against. An entry that fails leaves the files before it, and its own
partial file is deleted. Pass `onWritten` to hear of each file as it is completed, so that you
know what to clean up after a failure.

`extract`, `extractTo` and `archive` do their work on the IO dispatcher where the platform has
one, so you can call them from the main thread. The `dispatcher` parameter changes that.

## kotlinx-io adapters

```kotlin
fun RawSource.readAllBytes(): ByteArray
fun RawSource.toRandomAccessSource(): RandomAccessSource
fun Codec.compress(source: RawSource): ByteArray
fun Codec.compress(source: RawSource, sink: RawSink): Long
fun Codec.decompress(source: RawSource, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray
fun Codec.decompress(source: RawSource, sink: RawSink, limits: ArchiveLimits = ArchiveLimits.DEFAULT): Long
```

Each adapter reads the source from its current position to its end. The two functions that take a
`RawSource` and a `RawSink` stream, so neither side has to fit in memory. The functions that
return a `ByteArray` hold the input and the output whole.

The caller owns the `RawSource` and the `RawSink` and must close them. An adapter flushes a
sink but does not close it, and it does not synchronize access to the source.
`toRandomAccessSource()` drains the source into a `ByteArray`, and closing its result does not
close the original source. For a file, use `FileRandomAccessSource` instead.
