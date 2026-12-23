import io.github.yuroyami.archivekodec.base.ArchiveException;
import io.github.yuroyami.archivekodec.codec.ByteSource;
import io.github.yuroyami.archivekodec.codec.CodecId;
import io.github.yuroyami.archivekodec.codec.Decoder;
import io.github.yuroyami.archivekodec.codec.SplittableDecoder;
import io.github.yuroyami.archivekodec.codec.StreamPart;
import io.github.yuroyami.archivekodec.Codecs;
import io.github.yuroyami.archivekodec.security.ArchiveLimits;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

/**
 * Decodes the input with the decoder of {@code Codecs.REGISTRY} named by the {@code fuzz.codec}
 * system property four ways: the whole array; streamed from a source that hands out uneven
 * pieces into a sink; pulled piece by piece from {@code source}; and, for a {@link SplittableDecoder}, part by part as archivekodec-parallel
 * does. A decoder may only return output within the limits or throw an {@link ArchiveException};
 * any other exception or error, including running out of memory, is a finding, and so is a
 * stream, a pull or a split that succeeds with other bytes than the array path. {@link Targets} lists
 * every id.
 */
public final class CodecFuzzer {
    private static final ArchiveLimits LIMITS = FuzzLimits.LIMITS;
    private static final String ID = System.getProperty("fuzz.codec", "deflate");
    private static final Decoder DECODER = Codecs.REGISTRY.decoder(new CodecId(ID));

    public static void fuzzerTestOneInput(byte[] data) {
        if (DECODER == null) throw new IllegalStateException("no decoder for fuzz.codec " + ID);
        byte[] whole = null;
        try {
            whole = DECODER.decompress(data, LIMITS);
            if (whole.length > LIMITS.getMaxUncompressedBytes()) throw new AssertionError("output past the limit: " + whole.length);
        } catch (ArchiveException expected) {
            // Damage and limits are reported this way.
        }
        streamed(data, whole);
        pulled(data, whole);
        split(data, whole);
    }

    private static void streamed(byte[] data, byte[] whole) {
        Chunks.Keep sink = new Chunks.Keep(LIMITS.getMaxUncompressedBytes());
        long written;
        try {
            written = DECODER.decompress(Chunks.source(data), sink, LIMITS);
        } catch (ArchiveException expected) {
            // The stream may refuse what the array path takes (a window too large to stream, say).
            return;
        }
        byte[] out = sink.bytes.toByteArray();
        if (written != out.length) throw new AssertionError("streaming reported " + written + " bytes and wrote " + out.length);
        if (whole != null && !Arrays.equals(whole, out)) throw new AssertionError("streaming gave other bytes than the array path");
    }

    private static void pulled(byte[] data, byte[] whole) {
        Chunks.Keep sink = new Chunks.Keep(LIMITS.getMaxUncompressedBytes());
        try (ByteSource source = DECODER.source(Chunks.source(data), LIMITS)) {
            Chunks.pull(source, sink);
        } catch (ArchiveException expected) {
            return;
        }
        if (whole != null && !Arrays.equals(whole, sink.bytes.toByteArray())) throw new AssertionError("pulling gave other bytes than the array path");
    }

    private static void split(byte[] data, byte[] whole) {
        if (!(DECODER instanceof SplittableDecoder)) return;
        SplittableDecoder splittable = (SplittableDecoder) DECODER;
        List<StreamPart> parts = splittable.parts(data);
        if (parts == null) return;
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (StreamPart part : parts) {
            if (part.getStart() < 0 || part.getEnd() > data.length || part.getStart() > part.getEnd()) {
                throw new AssertionError("part outside the input: " + part.getStart() + ".." + part.getEnd());
            }
            byte[] piece;
            try {
                piece = splittable.decodePart(data, part, LIMITS);
            } catch (ArchiveException expected) {
                return;
            }
            if (part.getDecodedSize() >= 0 && piece.length != part.getDecodedSize()) {
                throw new AssertionError("part declared " + part.getDecodedSize() + " bytes and gave " + piece.length);
            }
            joined.write(piece, 0, piece.length);
            // archivekodec-parallel stops at the limit; so does this.
            if (joined.size() > LIMITS.getMaxUncompressedBytes()) return;
        }
        if (whole != null && !Arrays.equals(whole, joined.toByteArray())) throw new AssertionError("the parts gave other bytes than the array path");
    }
}
