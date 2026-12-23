import io.github.yuroyami.archivekodec.archive.ArchiveEntry;
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions;
import io.github.yuroyami.archivekodec.archive.ar.ArStreamReader;
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamReader;
import io.github.yuroyami.archivekodec.archive.tar.TarStreamReader;
import io.github.yuroyami.archivekodec.archive.tar.TarStreamSink;
import io.github.yuroyami.archivekodec.archive.tar.TarStreamVisitor;
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader;
import io.github.yuroyami.archivekodec.base.ArchiveException;
import io.github.yuroyami.archivekodec.security.ArchiveLimits;

/**
 * Reads the input front to back with the streaming reader named by the {@code fuzz.format}
 * system property (zip, tar, ar or cpio), from a source that hands out uneven pieces, reading every
 * entry's data into a sink; for tar it also pushes the input through a {@link TarStreamSink} in
 * uneven pieces. Only {@link ArchiveException} may escape, and no sink may get more than the
 * limits allow. {@link Targets} lists every id.
 */
public final class StreamReaderFuzzer {
    private static final ArchiveLimits LIMITS = FuzzLimits.LIMITS;
    private static final ArchiveOpenOptions OPTIONS = options();
    private static final String FORMAT = System.getProperty("fuzz.format", "zip");
    static final String[] FORMATS = {"zip", "tar", "ar", "cpio"};

    private static ArchiveOpenOptions options() {
        ArchiveOpenOptions.Builder builder = new ArchiveOpenOptions.Builder();
        builder.setLimits(LIMITS);
        return builder.build();
    }

    public static void fuzzerTestOneInput(byte[] data) {
        long limit = LIMITS.getMaxUncompressedBytes();
        try {
            switch (FORMAT) {
                case "zip": {
                    ZipStreamReader reader = new ZipStreamReader(Chunks.source(data), OPTIONS);
                    while (reader.next() != null) reader.read(new Chunks.Count(limit), LIMITS);
                    break;
                }
                case "tar": {
                    TarStreamReader reader = new TarStreamReader(Chunks.source(data), OPTIONS);
                    while (reader.next() != null) reader.read(new Chunks.Count(limit), LIMITS);
                    break;
                }
                case "ar": {
                    ArStreamReader reader = new ArStreamReader(Chunks.source(data), OPTIONS);
                    while (reader.next() != null) reader.read(new Chunks.Count(limit), LIMITS);
                    break;
                }
                case "cpio": {
                    CpioStreamReader reader = new CpioStreamReader(Chunks.source(data), OPTIONS);
                    while (reader.next() != null) reader.read(new Chunks.Count(limit), LIMITS);
                    break;
                }
                default:
                    throw new IllegalStateException("no stream reader for fuzz.format " + FORMAT);
            }
        } catch (ArchiveException expected) {
            // Damage and limits are reported this way.
        }
        if (FORMAT.equals("tar")) pushed(data, limit);
    }

    private static void pushed(byte[] data, long limit) {
        long[] total = {0};
        TarStreamSink sink = new TarStreamSink(new TarStreamVisitor() {
            @Override
            public void onEntry(ArchiveEntry entry) {
            }

            @Override
            public void onData(ArchiveEntry entry, byte[] bytes, int offset, int length) {
                total[0] += length;
                if (total[0] > limit) throw new AssertionError("pushed output past the limit: " + total[0]);
            }
        }, OPTIONS);
        try {
            int at = 0;
            int step = data.length == 0 ? 1 : 1 + (data[data.length - 1] & 0x3F);
            while (at < data.length) {
                int piece = Math.min(step, data.length - at);
                sink.write(data, at, piece);
                at += piece;
                step = 1 + (step * 7 + 3) % 97;
            }
            sink.finish();
        } catch (ArchiveException expected) {
        }
    }
}
