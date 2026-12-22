# Entry names and Zip-Slip

An entry name comes from the archive, so treat it as untrusted. Joining a name such as
`../../etc/passwd` to an output folder is the Zip-Slip vulnerability: the entry escapes the
folder that you meant to extract into and overwrites a file somewhere else on disk.

## What a reader does with an unsafe name

A listing keeps every name as stored, so one odd name does not hide the other entries. Use
`safePath` to tell the names apart. It is the path to write to, or null when `PathGuard` refuses
the name:

```kotlin
ArchiveKodec.open(source).use { reader ->
    for (entry in reader.entries()) {
        val path = entry.safePath ?: continue   // ../../etc/passwd, /etc/passwd, C:/x, "", control characters
    }
}
```

`extract` and `extractTo` check names themselves. A directory keeps every stored trailing slash,
as in `e//` and `./`. Use `isDirectory` to find directories, because a TAR directory does not need
a trailing slash.

To refuse the whole archive instead, turn the check of the listing on:

```kotlin
val strict = ArchiveOpenOptions { rejectUnsafeNames = true }
ArchiveKodec.open(source, strict).entries()    // throws ArchivePathException for the first unsafe name
```

A directory entry that names the root, such as `./` or `.`, passes that check.

## Build the output path

`rejectUnsafeNames` does not normalize the names that pass. Join `safePath`, or the result of
`sanitize`, to the output folder, never the raw name:

```kotlin
val safe = PathGuard.sanitize(entry.name)     // throws ArchivePathException
if (PathGuard.isSafe(entry.name)) { /* ... */ }
```

`sanitize` rejects empty names, control characters and NUL, absolute paths, Windows drive
letters and any `..` segment, also when they are written with backslashes. It removes `.`
segments and returns a relative path. A backslash that is safe stays: outside Windows, `a\b` is
the name of one file. `PortableNames` refuses or escapes it for Windows. ZIP entries made on
Windows that separate folders with a backslash are listed with forward slashes.

An archive made from the current folder can hold a directory entry named `.` or `./`. Skip it
with `PathGuard.isRootDirectory(entry)` before you call `sanitize`, because `sanitize` rejects
a name that resolves to the root. This form is an extension in the `archive` package, so import
`io.github.yuroyami.archivekodec.archive.isRootDirectory`; Java and Swift call
`isRootDirectory(entryName, isDirectory)`:

```kotlin
for (entry in reader.entries()) {
    if (PathGuard.isRootDirectory(entry)) continue
    val target = PathGuard.sanitize(entry.name)
}
```

`isRootDirectory` returns `false` for files and unsafe names, so it is not a safety check.
Sanitize every other name.

## Links

`sanitize` checks names, not links. A symbolic link (`entry.isSymbolicLink`) with a clean name
can still point outside the output folder, and a later file written through it lands there
too. Skip links, as `extract` does by default, or check each target before you create the link:

```kotlin
val resolved = PathGuard.resolveLink(entry.name, entry.linkTarget!!) // throws if it leaves the root
```

`resolveLink` resolves the target against the link's folder and refuses a target that leaves
the root. Create links only after every file is written, so no file is written through one.

## Name encodings

ZIP decodes a name as strict UTF-8 when bit 11 is set. Otherwise a valid Unicode Path extra
field (`0x7075`) whose CRC-32 matches the stored name wins over CP437. Two valid Unicode names
that disagree throw `ArchiveFormatException`. A stale CRC, an unknown version or a damaged
UTF-8 payload falls back to the stored name. TAR, ar and cpio use UTF-8. A name that the decoder
refuses does not fail the listing: it is read as UTF-8, with U+FFFD in place of each invalid
sequence. `entry.nameBytes` still holds the stored bytes.

Many tools write UTF-8 names without bit 11, and EPUB names are UTF-8.
`ArchiveNameDecoder.UTF8_OR_CP437` reads a name that is valid UTF-8 as UTF-8, and any other
name as CP437. Pass it in `ArchiveOpenOptions.nameDecoder` for such archives. Pure ASCII names
decode the same with every built-in decoder.

For another legacy encoding, pass your own `ArchiveNameDecoder` the same way. On the
JVM, for example:

```kotlin
val charset = Charset.forName("GBK")
val decoder = ArchiveNameDecoder { bytes -> String(bytes, charset) }
val options = ArchiveOpenOptions { nameDecoder = decoder }
ArchiveKodec.open(source, options).use { reader -> /* list and read entries */ }
```

ZIP's UTF-8 flag and a valid Unicode Path field still win over the decoder. There is no
automatic guess of the charset. `ArchiveNameDecoder.UTF8` and `ArchiveNameDecoder.CP437` work
on every target. The 7z and WIM readers store their names as UTF-16 and take no decoder.

`entry.nameBytes` returns a copy of the stored name bytes without padding or terminators. A
TAR prefix and base name are joined with the stored slash. ZIP keeps the header bytes also
when a Unicode Path field supplies the displayed name.
