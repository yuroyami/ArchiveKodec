package io.github.yuroyami.archivekodec.consumer;

import io.github.yuroyami.archivekodec.archive.RandomAccessSource;
import io.github.yuroyami.archivekodec.archive.ArchiveReader;
import io.github.yuroyami.archivekodec.archive.ArchiveReaders;
import io.github.yuroyami.archivekodec.archive.ArchiveEntry;
import io.github.yuroyami.archivekodec.archive.ArchiveTime;
import io.github.yuroyami.archivekodec.archive.EntrySpec;
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions;
import io.github.yuroyami.archivekodec.io.ArchiveKodecIo;
import io.github.yuroyami.archivekodec.security.PathGuard;
import io.github.yuroyami.archivekodec.security.ArchiveLimits;
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter;
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions;
import io.github.yuroyami.archivekodec.archive.ar.ArWriter;
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions;
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter;
import io.github.yuroyami.archivekodec.archive.cpio.InitramfsReader;
import io.github.yuroyami.archivekodec.archive.cpio.InitramfsSegment;
import io.github.yuroyami.archivekodec.archive.tar.TarWriter;
import io.github.yuroyami.archivekodec.codec.CodecId;
import io.github.yuroyami.archivekodec.wrapper.Gzip;
import io.github.yuroyami.archivekodec.wrapper.GzipHeader;
import io.github.yuroyami.archivekodec.Codecs;
import java.util.Collections;
import kotlinx.io.RawSource;

/** Compiles with the library and its IO module as the only direct dependencies. */
public final class IoConsumer {
    public byte[] decodeGzip(RawSource source) throws Exception {
        return ArchiveKodecIo.decompress(Codecs.getGZIP(), source);
    }

    public byte[] gzipWithHeader(byte[] bytes, String name) throws Exception {
        GzipHeader.Builder header = new GzipHeader.Builder();
        header.setName(name);
        header.setMtimeEpochSeconds(1700000000L);
        header.setOs(3);
        header.setHasHeaderCrc(true);
        return Gzip.compress(bytes, header.build());
    }

    public GzipHeader inspectGzipHeader(byte[] bytes) throws Exception {
        return Gzip.readHeader(bytes);
    }

    public long lastInitramfsOffset(RandomAccessSource source) throws Exception {
        ArchiveLimits.Builder limits = new ArchiveLimits.Builder();
        limits.setMaxSegments(100);
        ArchiveOpenOptions.Builder options = new ArchiveOpenOptions.Builder();
        options.setLimits(limits.build());
        InitramfsReader reader = new InitramfsReader(source, options.build());
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            long end = 0;
            for (InitramfsSegment segment : reader.segments()) {
                end = segment.getEndOffset();
                for (ArchiveEntry entry : segment.getEntries()) {
                    reader.read(entry);
                }
            }
            return end;
        }
    }

    private static EntrySpec entry(String name, byte[] data) {
        EntrySpec.Builder builder = new EntrySpec.Builder(name).data(data);
        builder.setLastModified(new ArchiveTime(1700000000L));
        builder.setUid(123L);
        builder.setGid(456L);
        builder.setMode(0644);
        return builder.build();
    }

    public byte[] writeTar(String name, byte[] data) throws Exception {
        return TarWriter.write(Collections.singletonList(entry(name, data)));
    }

    public byte[] writeCpio(String name, byte[] data) throws Exception {
        CpioWriteOptions.Builder options = new CpioWriteOptions.Builder();
        options.setDialect(CpioWriter.Dialect.CRC);
        return CpioWriter.write(Collections.singletonList(entry(name, data)), options.build());
    }

    public byte[] writeAr(String name, byte[] data) throws Exception {
        return ArWriter.write(Collections.singletonList(entry(name, data)));
    }

    public byte[] writeStoredZip(String name, byte[] data) throws Exception {
        EntrySpec.Builder builder = new EntrySpec.Builder(name).data(data);
        builder.setMethod(CodecId.STORE);
        ZipWriteOptions.Builder options = new ZipWriteOptions.Builder();
        options.setComment("from Java");
        return ZipWriter.write(Collections.singletonList(builder.build()), options.build());
    }

    public ArchiveLimits limits(long outputBytes) {
        ArchiveLimits.Builder builder = new ArchiveLimits.Builder();
        builder.setMaxUncompressedBytes(outputBytes);
        return builder.build();
    }

    public byte[] read(RawSource source) throws Exception {
        return ArchiveKodecIo.readAllBytes(source);
    }

    public RandomAccessSource wrap(RawSource source) throws Exception {
        return ArchiveKodecIo.toRandomAccessSource(source);
    }

    public boolean skipRootDirectory(ArchiveEntry entry) {
        return PathGuard.isRootDirectory(entry.getName(), entry.isDirectory());
    }

    public int entriesInScope(ArchiveReader reader) throws Exception {
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            return reader.entries().size();
        }
    }
}
