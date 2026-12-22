package io.github.yuroyami.archivekodec;

import io.github.yuroyami.archivekodec.base.*;
import io.github.yuroyami.archivekodec.archive.*;
import io.github.yuroyami.archivekodec.archive.ar.ArWriter;
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions;
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter;
import io.github.yuroyami.archivekodec.archive.tar.TarWriter;
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter;
import io.github.yuroyami.archivekodec.archive.zip.ZipReader;
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions;
import io.github.yuroyami.archivekodec.checksum.*;
import io.github.yuroyami.archivekodec.codec.*;
import io.github.yuroyami.archivekodec.codec.deflate.Deflate;
import io.github.yuroyami.archivekodec.codec.deflate.Inflate;
import io.github.yuroyami.archivekodec.codec.lz4.Lz4;
import io.github.yuroyami.archivekodec.codec.snappy.Snappy;
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs;
import io.github.yuroyami.archivekodec.security.*;
import io.github.yuroyami.archivekodec.wrapper.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.GZIPInputStream;

/** Real Java calls, executed by JavaInteropTest rather than merely compiled. */
public final class JavaInteropSmoke {
    private static final byte[] DATA = "123456789".getBytes(StandardCharsets.US_ASCII);

    public static void checksums() {
        equal(0xcbf43926L, Crc32.of(DATA));
        equal(0xe3069283L, Crc32c.of(DATA));
        equal(0x995dc9bbdf1939faL, Crc64.of(DATA));
        equal(0x091e01deL, Adler32.of(DATA));
        Checksum[] checksums = {new Crc32(), new Crc32c(), new Crc64(), new Adler32()};
        long[] expected = {0xcbf43926L, 0xe3069283L, 0x995dc9bbdf1939faL, 0x091e01deL};
        for (int i = 0; i < checksums.length; i++) {
            Checksum checksum = checksums[i];
            checksum.update(DATA);
            equal(expected[i], checksum.value());
            checksum.reset();
            checksum.update(DATA, 0, 4);
            checksum.update(DATA, 4);
            equal(expected[i], checksum.value());
        }
        equal(0x02cc5d05L, XxHash32.hash(new byte[0]));
        byte[] padded = "!abc?".getBytes(StandardCharsets.US_ASCII);
        equal(0x32d153ffL, XxHash32.hash(padded, 1, 3));
        equal(0x32d153ffL, XxHash32.hash(Arrays.copyOf(padded, 4), 1));
        equal(0x36b78ae7L, XxHash32.hash(new byte[0], 0, 0, 0x9e3779b1));
    }

    public static void codecs() throws Exception {
        bytes(DATA, Inflate.inflate(Deflate.encode(DATA)));
        bytes(DATA, Zlib.decompress(Zlib.compress(DATA)));
        bytes(DATA, Lz4.frameDecompress(Lz4.frameCompress(DATA)));
        bytes(DATA, Snappy.decompress(Snappy.compress(DATA)));
        bytes(DATA, Snappy.frameDecompress(Snappy.frameCompress(DATA)));
        byte[] gzip = Gzip.compress(DATA);
        bytes(DATA, Gzip.decompress(gzip));
        bytes(DATA, ArchiveKodec.decompress(gzip));
        bytes(DATA, ArchiveKodec.decompress(gzip, ArchiveLimits.DEFAULT));
        check(Codecs.byName("lz4") == Codecs.getLZ4(), "codec name lookup");
        check(Codecs.byFormat(ArchiveFormat.SNAPPY) == Codecs.getSNAPPY_FRAMED(), "framed format lookup");
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[16];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            bytes(DATA, output.toByteArray());
        }
        Codec[] codecs = {Codecs.getSTORE(), Codecs.getDEFLATE(), Codecs.getGZIP(), Codecs.getZLIB(),
            Codecs.getLZ4(), Codecs.getSNAPPY(), Codecs.getSNAPPY_FRAMED()};
        for (Codec codec : codecs) {
            check(Codecs.byId(codec.getId()) == codec, "static registry lookup");
            bytes(DATA, codec.decompress(codec.compress(DATA)));
        }
        check(Codecs.getGZIP() == Codecs.getGZIP(), "facade codec getter");
        check(Codecs.getImplemented().contains(Codecs.getGZIP().getId()), "facade codec list");
        final ArchiveLimits[] supplied = new ArchiveLimits[1];
        Codec custom = new Codec() {
            @Override public CodecId getId() { return CodecId.STORE; }
            @Override public byte[] compress(byte[] data) { return data; }
            @Override public byte[] decompress(byte[] data, ArchiveLimits limits) {
                supplied[0] = limits;
                return data;
            }
        };
        bytes(DATA, custom.decompress(DATA));
        check(supplied[0] == ArchiveLimits.DEFAULT, "Java implementation inherits default policy");
        check(new CodecId("STORE").equals(CodecId.STORE), "open codec value identity");
        CodecRegistry registry = Codecs.REGISTRY.with(custom);
        check(registry.byName("STORE") == custom, "Java registry name lookup");
        check(registry.methodCodec("zip", "0").equals(CodecId.STORE), "Java registry default method binding");
        check(Codecs.REGISTRY.byId(CodecId.STORE) == Codecs.getSTORE(), "immutable default registry");
        check(registry.withMethod("zip", "65535", custom.getId()).methodCodec("zip", "65535").equals(custom.getId()), "Java explicit method registration");
        EntrySpec.Builder storedFile = new EntrySpec.Builder("a.txt");
        storedFile.data(DATA);
        storedFile.setMethod(CodecId.STORE);
        EntrySpec storedEntry = storedFile.build();
        byte[] stored = ZipWriter.write(Collections.singletonList(storedEntry));
        ZipReader customReader = new ZipReader(new ByteArrayRandomAccessSource(stored), withCodecs(registry));
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(customReader)) {
            check(customReader.getCodecs() == registry, "Java custom reader constructor");
            supplied[0] = null;
            bytes(DATA, customReader.read(customReader.entries().get(0)));
            check(supplied[0] == customReader.getLimits(), "ZIP invokes Java replacement codec");
        }
        try {
            Gzip.decompress(new byte[0]);
            throw new AssertionError("malformed gzip accepted");
        } catch (ArchiveException expected) {
            check(expected instanceof ArchiveFormatException, "catchable checked format failure");
        }
    }

    private static ArchiveOpenOptions withCodecs(CodecRegistry codecs) {
        ArchiveOpenOptions.Builder options = new ArchiveOpenOptions.Builder();
        options.setCodecs(codecs);
        return options.build();
    }

    /** A reader composed from the ZIP module's own methods and the zstd module's registration. */
    public static void moduleComposition(byte[] zstdZip, byte[] expected) throws Exception {
        CodecRegistry codecs = ZstdCodecs.register(ZipReader.METHODS);
        check(codecs.byId(CodecId.ZSTD) == Codecs.getZSTD() && ZstdCodecs.getZSTD() == Codecs.getZSTD(), "the module's codec is the core's");
        ZipReader reader = new ZipReader(new ByteArrayRandomAccessSource(zstdZip), withCodecs(codecs));
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            bytes(expected, reader.read(reader.entries().get(0)));
        }
        ZipReader alone = new ZipReader(new ByteArrayRandomAccessSource(zstdZip), withCodecs(ZipReader.METHODS));
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(alone)) {
            alone.read(alone.entries().get(0));
            throw new AssertionError("ZIP method 93 read without the zstd module");
        } catch (ArchiveUnsupportedException e) {
            check(e.getMessage().contains(MethodModules.artifact(CodecId.ZSTD)), e.getMessage());
        }
    }

    public static void formatRegistry() throws Exception {
        ArchiveFormat format = new ArchiveFormat("custom");
        check(format.equals(new ArchiveFormat("CUSTOM")), "open format value identity");
        FormatSpec spec = new FormatSpec("custom",
            source -> source.getSize() >= 4 && RandomAccessSources.readFully(source, 0, 4)[0] == 'C',
            (source, options) -> new ArchiveReader() {
                @Override public ArchiveFormat getFormat() { return format; }
                @Override public ArchiveLimits getLimits() { return options.getLimits(); }
                @Override public java.util.List<ArchiveEntry> entries() { return Collections.emptyList(); }
                @Override public byte[] read(ArchiveEntry entry, ArchiveLimits limits) throws ArchiveException {
                    throw new ArchiveUnsupportedException("empty custom reader");
                }
                @Override public void close() throws ArchiveException { source.close(); }
            });
        FormatRegistry formats = Formats.REGISTRY.with(spec);
        check(formats.byId(format) == spec, "Java format lookup");
        check(Formats.REGISTRY.byId(format) == null, "independent default format registry");
        byte[] data = {'C', 'U', 'S', 'T'};
        check(ArchiveKodec.sniff(data, formats).equals(format), "Java custom detection");
        ArchiveOpenOptions.Builder settings = new ArchiveOpenOptions.Builder();
        settings.setLimits(ArchiveLimits.UNBOUNDED);
        settings.setFormats(formats);
        ArchiveOpenOptions options = settings.build().copy();
        TrackingSource source = new TrackingSource(data);
        ArchiveReader reader = ArchiveKodec.open(source, options);
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            check(reader.getFormat().equals(format), "Java custom reader");
            check(reader.getLimits() == ArchiveLimits.UNBOUNDED, "Java factory policy");
            check(reader.entries().isEmpty(), "Java factory return type");
        }
        check(source.closed, "Java custom reader owns source");
        settings.setFormat(format);
        ArchiveReader explicit = ArchiveKodec.open(new byte[0], settings.build());
        explicit.close();
    }

    public static void readers() throws Exception {
        byte[] zip = ZipWriter.write(Collections.singletonList(EntrySpec.file("file.txt", DATA)));
        ArchiveLimits.Builder builder = new ArchiveLimits.Builder();
        builder.setMaxUncompressedBytes(3);
        TrackingSource source = new TrackingSource(zip);
        byte[] prefix = new byte[4];
        equal(4, source.read(0, prefix));
        bytes(Arrays.copyOf(zip, 4), prefix);
        bytes(prefix, RandomAccessSources.readFully(source, 0, 4));
        check(Magic.sniff(source) == ArchiveFormat.ZIP, "static source detection");
        check(ArchiveKodec.sniff(zip) == ArchiveFormat.ZIP, "static buffer detection");
        ArchiveOpenOptions.Builder settings = new ArchiveOpenOptions.Builder();
        settings.setNameDecoder(ArchiveNameDecoder.CP437);
        settings.setLimits(builder.build());
        ArchiveReader reader = ArchiveKodec.open(source, settings.build());
        try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
            ArchiveEntry entry = reader.entries().get(0);
            check(Integer.valueOf(8).equals(entry.getZipMethod()), "Java raw ZIP compression method");
            try {
                reader.read(entry);
                throw new AssertionError("reader policy ignored by short overload");
            } catch (DecompressionBombException expected) {
                check(expected.getMessage() != null, "checked limit failure");
            }
            bytes(DATA, reader.read(entry, ArchiveLimits.UNBOUNDED));
            check(PathGuard.isSafe(entry.getName()), "static path check");
            check("file.txt".equals(PathGuard.sanitize("./file.txt")), "static path sanitizer");
            check(!PathGuard.isRootDirectory(entry.getName(), entry.isDirectory()), "static directory check");
        }
        check(source.closed, "try-with-resources closes owned source");
        try {
            reader.entries();
            throw new AssertionError("closed reader accepted");
        } catch (ArchiveClosedException expected) {
            check(expected.getMessage() != null, "catchable lifecycle failure");
        }
    }

    public static void buildersAndWriters() throws Exception {
        check(ArchiveLimits.invoke().equals(ArchiveLimits.DEFAULT), "static limits factory");
        check(ArchiveLimits.DEFAULT.copy().equals(ArchiveLimits.DEFAULT), "limits copy overload");
        check(GzipHeader.invoke().equals(GzipHeader.DEFAULT), "static header factory");
        GzipHeader.Builder header = new GzipHeader.Builder();
        header.setName("file.txt");
        header.setHasHeaderCrc(true);
        check("file.txt".equals(Gzip.readHeader(Gzip.compress(DATA, header.build().copy())).getName()),
            "Java header builder round trip");
        java.util.List<EntrySpec> files = Collections.singletonList(EntrySpec.file("file.txt", DATA));
        CpioWriteOptions.Builder crc = new CpioWriteOptions.Builder();
        crc.setDialect(CpioWriter.Dialect.CRC);
        ZipWriteOptions.Builder commented = new ZipWriteOptions.Builder();
        commented.setComment("from Java");
        byte[][] archives = {ZipWriter.write(files), ZipWriter.write(files, commented.build()),
            TarWriter.write(files), ArWriter.write(files), CpioWriter.write(files), CpioWriter.write(files, crc.build())};
        for (byte[] archive : archives) {
            ArchiveReader reader = ArchiveKodec.open(Gzip.compress(archive));
            try (AutoCloseable resource = ArchiveReaders.asAutoCloseable(reader)) {
                bytes(DATA, reader.read(reader.entries().get(0)));
            }
        }
        Throwable cause = new IllegalStateException("source failure");
        check(new ArchiveException("failure").getCause() == null, "short base exception constructor");
        check(new ArchiveIOException("failure", cause).getCause() == cause, "short IO exception constructor");
        check(new ArchiveUnsupportedException("failure").getOffset() == null, "short unsupported constructor");
        check(new ArchiveFormatException("failure", 7L).getOffset() == 7L, "short format constructor");
        check(new ArchiveClosedException("failure").getEntryName() == null, "short closed constructor");
    }

    private static final class TrackingSource implements RandomAccessSource {
        private final byte[] data;
        private boolean closed;
        TrackingSource(byte[] data) { this.data = data; }
        @Override public long getSize() { return data.length; }
        @Override public int read(long offset, byte[] into, int intoOffset, int length) {
            if (length == 0) return 0;
            if (offset >= data.length) return -1;
            int count = Math.min(length, data.length - (int) offset);
            System.arraycopy(data, (int) offset, into, intoOffset, count);
            return count;
        }
        @Override public void close() { closed = true; }
    }

    private static void bytes(byte[] expected, byte[] actual) {
        check(Arrays.equals(expected, actual), "byte content differs");
    }

    private static void equal(long expected, long actual) {
        check(expected == actual, "expected " + expected + ", got " + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
