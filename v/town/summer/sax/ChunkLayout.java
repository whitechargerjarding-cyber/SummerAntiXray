package town.summer.sax;

import org.bukkit.Bukkit;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/** One wire layout per server. The plugin checks the adapter protocol before attaching. */
final class ChunkLayout {
    @SuppressWarnings("deprecation")
    private static final int PROTOCOL = Bukkit.getUnsafe().getProtocolVersion();

    // 1.21.5 removed array lengths. Some encoders still reserve their space at the end.
    private static final int FIXED_ARRAYS = 770;
    private static final int TWO_COUNTERS = 775;

    static void writeCounters(ByteArrayOutputStream out, int count) {
        out.write(count >>> 8);
        out.write(count);
        if (PROTOCOL >= TWO_COUNTERS) {
            out.write(0);
            out.write(0);
        }
    }

    static void skipCounters(ByteBuffer in) {
        in.getShort();
        if (PROTOCOL >= TWO_COUNTERS) in.getShort();
    }

    static void checkLength(ByteBuffer in, int words) {
        if (PROTOCOL < FIXED_ARRAYS && Column.read(in) != words)
            throw new IllegalArgumentException("packed length");
    }

    static void writeLength(ByteArrayOutputStream out, int words) {
        if (PROTOCOL < FIXED_ARRAYS) Column.put(out, words);
    }

    static void checkTail(ByteBuffer in) {
        if (!in.hasRemaining()) return;
        if (PROTOCOL != FIXED_ARRAYS) throw new IllegalArgumentException("extra section data");
        while (in.hasRemaining())
            if (in.get() != 0) throw new IllegalArgumentException("nonzero section padding");
    }
}
