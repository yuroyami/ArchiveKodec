import io.github.yuroyami.archivekodec.base.ArchiveException;
import io.github.yuroyami.archivekodec.ArchiveKodec;
import io.github.yuroyami.archivekodec.archive.ArchiveEntry;
import io.github.yuroyami.archivekodec.archive.FormatRegistry;
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions;
import io.github.yuroyami.archivekodec.archive.ArchiveReader;
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider;
import io.github.yuroyami.archivekodec.Formats;

/**
 * Opens the input as the archive format named by the {@code fuzz.format} system property, or
 * whatever the sniffer detects when it is unset, then lists it and reads, verifies and
 * re-reads every entry: whole, into a sink (the streaming path of ZIP, CAB, 7z and RAR), and all
 * at once through {@code readEach} (the solid paths of 7z, WIM and RPM). Only
 * {@link ArchiveException} may escape, and no sink may get more than the limits allow.
 */
public final class ArchiveFuzzer {
    private static final String FORMAT = System.getProperty("fuzz.format");
    private static final ArchiveOpenOptions OPTIONS = options();

    private static ArchiveOpenOptions options() {
        ArchiveOpenOptions.Builder builder = new ArchiveOpenOptions.Builder();
        builder.setLimits(FuzzLimits.LIMITS);
        // A password lets the fuzzer reach the decryption paths too.
        builder.setPassword(ArchivePasswordProvider.Companion.of("password"));
        return builder.build();
    }

    public static void fuzzerTestOneInput(byte[] data) {
        try {
            ArchiveReader reader = ArchiveKodec.open(data, Formats.REGISTRY, FORMAT, OPTIONS);
            try {
                for (ArchiveEntry entry : reader.entries()) {
                    try {
                        reader.read(entry);
                    } catch (ArchiveException expected) {
                        // One damaged member must not hide the others, or break them.
                    }
                }
                // A second pass reads through whatever state the first one left behind, into sinks.
                long limit = FuzzLimits.LIMITS.getMaxUncompressedBytes();
                for (ArchiveEntry entry : reader.entries()) {
                    try {
                        Chunks.Count sink = new Chunks.Count(limit);
                        long written = reader.read(entry, sink, FuzzLimits.LIMITS);
                        if (written != sink.total) throw new AssertionError("read reported " + written + " bytes and wrote " + sink.total);
                    } catch (ArchiveException expected) {
                    }
                }
                try {
                    reader.readEach(reader.entries(), entry -> new Chunks.Count(limit));
                } catch (ArchiveException expected) {
                }
            } finally {
                reader.close();
            }
        } catch (ArchiveException expected) {
        }
    }
}
