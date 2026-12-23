import io.github.yuroyami.archivekodec.Codecs;
import io.github.yuroyami.archivekodec.Formats;
import io.github.yuroyami.archivekodec.archive.FormatSpec;
import io.github.yuroyami.archivekodec.codec.CodecId;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Prints one fuzz target per line, "codec id" for every decoder of {@code Codecs.REGISTRY},
 * "archive id" for every format of {@code Formats.REGISTRY} and "stream id" for every streaming
 * reader of {@link StreamReaderFuzzer}, so CI fuzzes a new codec or format without an edit.
 * STORE is skipped: it copies its input.
 */
public final class Targets {
    /** The system property [name]. A default would hide a run that fuzzes another target than it says. */
    static String required(String name) {
        String value = System.getProperty(name);
        if (value == null) throw new IllegalStateException("the system property " + name + " is not set");
        System.err.println("Fuzzing " + name + "=" + value);
        return value;
    }

    /** The streaming readers of {@link StreamReaderFuzzer}. */
    private static final String[] STREAMS = {"zip", "tar", "ar", "cpio"};

    public static void main(String[] args) {
        TreeSet<String> codecs = new TreeSet<>();
        for (CodecId id : Codecs.REGISTRY.getImplemented()) {
            if (!id.getName().equals("store") && Codecs.REGISTRY.decoder(id) != null) codecs.add(id.getName());
        }
        List<String> formats = new ArrayList<>();
        for (FormatSpec spec : Formats.REGISTRY.getFormats()) formats.add(spec.getId().getName());
        for (String id : codecs) System.out.println("codec " + id);
        for (String id : formats) System.out.println("archive " + id);
        for (String id : STREAMS) System.out.println("stream " + id);
    }
}
