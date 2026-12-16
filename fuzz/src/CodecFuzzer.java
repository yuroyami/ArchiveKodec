import io.github.yuroyami.archivekodec.base.ArchiveException;
import io.github.yuroyami.archivekodec.codec.CodecId;
import io.github.yuroyami.archivekodec.codec.Decoder;
import io.github.yuroyami.archivekodec.Codecs;
import io.github.yuroyami.archivekodec.security.ArchiveLimits;

/**
 * Decodes the input with the decoder of {@code Codecs.REGISTRY} named by the {@code fuzz.codec}
 * system property. A decoder may only return output within the limits or throw an
 * {@link ArchiveException}; any other exception or error, including running out of memory, is
 * a finding. {@link Targets} lists every id.
 */
public final class CodecFuzzer {
    private static final ArchiveLimits LIMITS = FuzzLimits.LIMITS;
    private static final String ID = System.getProperty("fuzz.codec", "deflate");
    private static final Decoder DECODER = Codecs.REGISTRY.decoder(new CodecId(ID));

    public static void fuzzerTestOneInput(byte[] data) {
        if (DECODER == null) throw new IllegalStateException("no decoder for fuzz.codec " + ID);
        try {
            byte[] out = DECODER.decompress(data, LIMITS);
            if (out.length > LIMITS.getMaxUncompressedBytes()) throw new AssertionError("output past the limit: " + out.length);
        } catch (ArchiveException expected) {
            // Damage and limits are reported this way.
        }
    }
}
