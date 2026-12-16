import io.github.yuroyami.archivekodec.Codecs;
import io.github.yuroyami.archivekodec.Formats;
import io.github.yuroyami.archivekodec.archive.FormatSpec;
import io.github.yuroyami.archivekodec.codec.CodecId;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Prints one fuzz target per line, "codec id" for every decoder of {@code Codecs.REGISTRY} and
 * "archive id" for every format of {@code Formats.REGISTRY}, so CI fuzzes a new codec or format
 * without an edit. STORE is skipped: it copies its input.
 */
public final class Targets {
    public static void main(String[] args) {
        TreeSet<String> codecs = new TreeSet<>();
        for (CodecId id : Codecs.REGISTRY.getImplemented()) {
            if (!id.getName().equals("store") && Codecs.REGISTRY.decoder(id) != null) codecs.add(id.getName());
        }
        List<String> formats = new ArrayList<>();
        for (FormatSpec spec : Formats.REGISTRY.getFormats()) formats.add(spec.getId().getId());
        for (String id : codecs) System.out.println("codec " + id);
        for (String id : formats) System.out.println("archive " + id);
    }
}
