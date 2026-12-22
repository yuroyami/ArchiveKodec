# Java

Java uses the JVM artifact directly. The library exposes static utilities such as
`Gzip.compress(bytes)` and `ArchiveKodec.open(source)`, overloads in place of Kotlin's default
arguments, and fields such as `ArchiveLimits.DEFAULT`. Every method that throws declares its
checked archive exceptions, so Java callers must catch or declare them.

```java
import io.github.yuroyami.archivekodec.ArchiveKodec;
import io.github.yuroyami.archivekodec.archive.ArchiveEntry;
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions;
import io.github.yuroyami.archivekodec.archive.ArchiveReader;
import io.github.yuroyami.archivekodec.archive.ArchiveReaders;
import io.github.yuroyami.archivekodec.archive.EntrySpec;
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter;
import io.github.yuroyami.archivekodec.checksum.Crc32;
import io.github.yuroyami.archivekodec.security.ArchiveLimits;
import io.github.yuroyami.archivekodec.wrapper.Gzip;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

public class Example {
    public static void main(String[] args) throws Exception {
        byte[] original = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] restored = Gzip.decompress(Gzip.compress(original));
        long crc = Crc32.of(restored);

        ArchiveLimits.Builder settings = new ArchiveLimits.Builder();
        settings.setMaxUncompressedBytes(1024 * 1024);
        settings.setMaxEntries(100);
        byte[] zip = ZipWriter.write(Collections.singletonList(
            EntrySpec.file("hello.txt", restored)));
        ArchiveOpenOptions.Builder options = new ArchiveOpenOptions.Builder();
        options.setLimits(settings.build());
        ArchiveReader reader = ArchiveKodec.open(zip, options.build());
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            ArchiveEntry entry = reader.entries().get(0);
            byte[] content = reader.read(entry); // uses this reader's limits
            System.out.println(new String(content, StandardCharsets.UTF_8));
        }
    }
}
```

## Where things are

- Codec instances are static getters such as `Codecs.getGZIP()`. Each codec is
  its own object, created on first use. `codec.decompress(bytes)` uses `ArchiveLimits.DEFAULT`.
- A checksum updates with `checksum.update(bytes)` or `checksum.update(bytes, offset)`.
- Builders replace Kotlin's lambda configuration: `ArchiveLimits.Builder`,
  `GzipHeader.Builder` and `EntrySpec.Builder(name)`, each with `build()`.
- The top-level functions live in `RandomAccessSources` (such as
  `RandomAccessSources.readFully(source, offset, length)`) and `ArchiveReaders` (such as
  `ArchiveReaders.asAutoCloseable(reader)`).
- In `archivekodec-io`, the adapters live in `ArchiveKodecIo`, such as
  `ArchiveKodecIo.readAllBytes(source)` and `ArchiveKodecIo.decompress(codec, source)`.

## Modules and bytecode

The jars hold Java 8 class files (major version 52), compiled against the Java 8 API.
Every module's jar declares a JPMS module name in a `module-info.class`, to `requires` on the
module path:

| Artifact | JPMS module |
| --- | --- |
| `archivekodec` | `io.github.yuroyami.archivekodec` |
| `archivekodec-archive-api` | `io.github.yuroyami.archivekodec.archive.api` |
| `archivekodec-base` | `io.github.yuroyami.archivekodec.base` |
| `archivekodec-brotli` | `io.github.yuroyami.archivekodec.brotli` |
| `archivekodec-brotli-encoder` | `io.github.yuroyami.archivekodec.brotli.encoder` |
| `archivekodec-bzip2` | `io.github.yuroyami.archivekodec.bzip2` |
| `archivekodec-cab-wim` | `io.github.yuroyami.archivekodec.cabwim` |
| `archivekodec-crypto-builtin` | `io.github.yuroyami.archivekodec.crypto.builtin` |
| `archivekodec-dmg` | `io.github.yuroyami.archivekodec.dmg` |
| `archivekodec-document` | `io.github.yuroyami.archivekodec.document` |
| `archivekodec-fast` | `io.github.yuroyami.archivekodec.fast` |
| `archivekodec-flate` | `io.github.yuroyami.archivekodec.flate` |
| `archivekodec-io` | `io.github.yuroyami.archivekodec.io` |
| `archivekodec-iso` | `io.github.yuroyami.archivekodec.iso` |
| `archivekodec-lha` | `io.github.yuroyami.archivekodec.lha` |
| `archivekodec-lzfse` | `io.github.yuroyami.archivekodec.lzfse` |
| `archivekodec-lzma` | `io.github.yuroyami.archivekodec.lzma` |
| `archivekodec-parallel` | `io.github.yuroyami.archivekodec.parallel` |
| `archivekodec-ppmd` | `io.github.yuroyami.archivekodec.ppmd` |
| `archivekodec-rar` | `io.github.yuroyami.archivekodec.rar` |
| `archivekodec-rpm` | `io.github.yuroyami.archivekodec.rpm` |
| `archivekodec-sevenzip` | `io.github.yuroyami.archivekodec.sevenzip` |
| `archivekodec-squashfs` | `io.github.yuroyami.archivekodec.squashfs` |
| `archivekodec-unix` | `io.github.yuroyami.archivekodec.unix` |
| `archivekodec-xar` | `io.github.yuroyami.archivekodec.xar` |
| `archivekodec-zip` | `io.github.yuroyami.archivekodec.zip` |
| `archivekodec-zstd` | `io.github.yuroyami.archivekodec.zstd` |

`archivekodec-crypto` declares none, so Java takes `archivekodec.crypto.jvm` from the file
name. Its classes are in `io.github.yuroyami.archivekodec.crypto.platform`, so it shares no
package with the core, and the jars load together on the module path.

A Maven project depends on the platform artifact, as [Install](index.md#install) shows.
