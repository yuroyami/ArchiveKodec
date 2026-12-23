import io.github.yuroyami.archivekodec.base.ArchiveException;
import io.github.yuroyami.archivekodec.codec.ByteSink;
import io.github.yuroyami.archivekodec.codec.ByteSource;
import java.io.ByteArrayOutputStream;

/** Sources that hand out their bytes in uneven pieces, and sinks that count or keep what they get. */
final class Chunks {
    /** A source over [data] whose reads return 1 to 64 bytes, in a pattern seeded from the input. */
    static ByteSource source(byte[] data) {
        int[] state = {data.length == 0 ? 1 : (data[0] & 0xFF) * 31 + data.length, 0};
        return (into, offset, length) -> {
            if (length == 0) return 0;
            if (state[1] >= data.length) return -1;
            state[0] = state[0] * 1103515245 + 12345;
            int piece = Math.min(Math.min(length, 1 + ((state[0] >>> 16) & 63)), data.length - state[1]);
            System.arraycopy(data, state[1], into, offset, piece);
            state[1] += piece;
            return piece;
        };
    }

    /** A sink that keeps its bytes, failing as a finding past [limit]. */
    static final class Keep implements ByteSink {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final long limit;

        Keep(long limit) {
            this.limit = limit;
        }

        @Override
        public void write(byte[] b, int offset, int length) {
            if (offset < 0 || length < 0 || offset + length > b.length) throw new AssertionError("bad sink write " + offset + "+" + length);
            bytes.write(b, offset, length);
            if (bytes.size() > limit) throw new AssertionError("streamed output past the limit: " + bytes.size());
        }
    }

    /** A sink that only counts, failing as a finding past [limit]. */
    static final class Count implements ByteSink {
        long total;
        private final long limit;

        Count(long limit) {
            this.limit = limit;
        }

        @Override
        public void write(byte[] b, int offset, int length) {
            if (offset < 0 || length < 0 || offset + length > b.length) throw new AssertionError("bad sink write " + offset + "+" + length);
            total += length;
            if (total > limit) throw new AssertionError("streamed output past the limit: " + total);
        }
    }

    /** Read [source] to its end into [sink], in pieces of uneven sizes. */
    static void pull(ByteSource source, ByteSink sink) throws ArchiveException {
        byte[] buffer = new byte[4099];
        int step = 1;
        while (true) {
            int n = source.read(buffer, 1, step);
            if (n == -1) return;
            if (n < 1 || n > step) throw new AssertionError("a read of " + step + " bytes returned " + n);
            sink.write(buffer, 1, n);
            step = 1 + (step * 7 + 3) % 4098;
        }
    }

    private Chunks() {}
}
