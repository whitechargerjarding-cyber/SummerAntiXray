package sax.gen;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.lang.instrument.*;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import javax.crypto.*;
import javax.crypto.spec.SecretKeySpec;

public final class Kernel {
    static final List<String> NAMES =
            List.of(
                    "ore_diamond",
                    "ore_diamond_medium",
                    "ore_diamond_large",
                    "ore_diamond_buried",
                    "ore_ancient_debris_large",
                    "ore_debris_small");
    static final LongAdder[] counts =
            NAMES.stream().map(x -> new LongAdder()).toArray(LongAdder[]::new);
    // Operator diagnostics only. Expose no identifiers, seed inputs or coordinates.
    private static volatile boolean armed;

    public static void markArmed() {
        armed = true;
    }

    public static String observation() {
        if (!armed) return "生成未挂接，请检查 Java Agent 参数和核心版本。";
        if (sink == null || overlay == null) return "生成记录未接通，请恢复同一版本的插件与生成组件后重启。";
        StringJoiner seen = new StringJoiner("、");
        String[] labels = {"钻石常规", "钻石中型", "钻石大型", "钻石埋藏", "残骸大型", "残骸小型", "普通青金石来源", "埋藏青金石来源"};
        for (int i = 0; i < stored.length; i++) if (stored[i].sum() > 0) seen.add(labels[i]);
        return "生成已挂接。本次启动" + (seen.length() == 0 ? "尚未观察到写入。" : "已记录写入的来源为" + seen + "。");
    }

    public static String status() {
        long[] calls = Arrays.stream(counts).mapToLong(LongAdder::sum).toArray();
        long[] writes = Arrays.stream(stored, 0, 6).mapToLong(LongAdder::sum).toArray();
        String state =
                !armed
                        ? "NOT_ARMED"
                        : sink == null || overlay == null
                                ? "PARTIAL"
                                : Arrays.stream(writes).sum() == 0
                                        ? "WAITING"
                                        : Arrays.stream(writes).min().orElse(0) > 0
                                                ? "OBSERVED_6"
                                                : "OBSERVED_SOME";
        return state
                + " host="
                + (sink != null)
                + " background="
                + (overlay != null)
                + " calls="
                + Arrays.toString(calls)
                + " writes="
                + Arrays.toString(writes)
                + " changes="
                + updates.sum()
                + " lapis="
                + stored[6]
                + ","
                + stored[7];
    }

    private static byte[] prk;
    static UUID id;
    static final ThreadLocal<Context> LOCAL = new ThreadLocal<>();

    public static synchronized void start(byte[] key, UUID world) throws Exception {
        if (prk != null) throw new IllegalStateException();
        id = world;
        prk = mac("SummerAntiXray/v1".getBytes(UTF_8)).doFinal(key);
    }

    static final String VERSION = "4.0.0-lab5";

    public static String version() {
        return prk == null ? "" : VERSION;
    }

    static Mac mac(byte[] key) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m;
    }

    static Mac derive(String dim, String feature) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeLong(id.getMostSignificantBits());
            out.writeLong(id.getLeastSignificantBits());
            for (String s : List.of("v1", dim, "underground_ores", "minecraft:" + feature)) {
                byte[] data = s.getBytes(UTF_8);
                out.writeInt(data.length);
                out.write(data);
            }
            out.writeByte(1); // HKDF expand, first 32-byte block
        }
        return mac(mac(prk).doFinal(bytes.toByteArray()));
    }

    static final class Context {
        int path = -1, x, z, layer;
        final IdentityHashMap<Object, Integer> slots = new IdentityHashMap<>();
        final IdentityHashMap<Object, Mac[]> domains = new IdentityHashMap<>();
        final Constructor<?> xor, random;
        final ByteBuffer message = ByteBuffer.allocate(12), output = ByteBuffer.allocate(32);

        Context(ClassLoader cl) throws Exception {
            xor =
                    cl.loadClass("net.minecraft.world.level.levelgen.XoroshiroRandomSource")
                            .getConstructor(long.class, long.class);
            random =
                    cl.loadClass("net.minecraft.world.level.levelgen.WorldgenRandom")
                            .getConstructor(cl.loadClass("net.minecraft.util.RandomSource"));
        }
    }

    public static Object select(
            Object original, Object feature, Supplier<?> name, Object level, int x, int z)
            throws Exception {
        Context c = LOCAL.get();
        if (c == null) {
            c = new Context(original.getClass().getClassLoader());
            LOCAL.set(c);
        }
        c.path = -1;
        c.layer = 0;
        Integer index = c.slots.get(feature);
        if (index == null) {
            String label = String.valueOf(name.get());
            int sep = label.lastIndexOf(" / minecraft:");
            index =
                    sep >= 0 && label.endsWith("]")
                            ? NAMES.indexOf(
                                    label.substring(
                                            sep + " / minecraft:".length(), label.length() - 1))
                            : -1;
            if (index < 0 && NAMES.stream().anyMatch(k -> label.contains("minecraft:" + k)))
                throw new IllegalStateException("check registry format " + label);
            // Capture only: never append these to the list of private random domains.
            if (index < 0) {
                if (label.endsWith(" / minecraft:ore_lapis]")) index = 6;
                else if (label.endsWith(" / minecraft:ore_lapis_buried]")) index = 7;
            }
            if (index < 0) {
                if (label.endsWith(" / minecraft:ore_clay]")) index = -2;
                if (label.endsWith(" / minecraft:ore_tuff]")) index = -3;
                if (label.endsWith(" / minecraft:lush_caves_clay]")) index = -4;
                if (label.endsWith(" / minecraft:ore_andesite_lower]")) index = -5;
                if (label.endsWith(" / minecraft:ore_gravel]")) index = -6;
                if (label.endsWith(" / minecraft:ore_diorite_lower]")) index = -7;
            }
            c.slots.put(feature, index);
        }
        if (index <= -2) {
            c.layer = -1 - index;
            c.x = x;
            c.z = z;
        }
        if (index < 0) return original;
        Mac[] domain = c.domains.get(level);
        if (domain == null) {
            var key = level.getClass().getMethod("dimension").invoke(level);
            String dim = key.getClass().getMethod("identifier").invoke(key).toString();
            domain = new Mac[NAMES.size()];
            for (int i = 0; i < domain.length; i++) {
                if (dim.equals(i < 4 ? "minecraft:overworld" : "minecraft:the_nether"))
                    domain[i] = derive(dim, NAMES.get(i));
            }
            c.domains.put(level, domain);
        }
        if (index >= 6) {
            if (domain[0] != null && lapis != null) {
                c.path = index;
                c.x = x;
                c.z = z;
            }
            return original;
        }
        Mac func = domain[index];
        if (func == null) return original;
        long lo, hi;
        int counter = 0;
        do {
            c.message.clear().putInt(x).putInt(z).putInt(counter++);
            func.update(c.message.array());
            func.doFinal(c.output.array(), 0);
            lo = c.output.getLong(0);
            hi = c.output.getLong(8);
        } while ((lo | hi) == 0);
        Object stream = c.random.newInstance(xorOf(c, lo, hi));
        if (sink == null || overlay == null)
            throw new IllegalStateException("缺少矿位记录组件，请检查插件版本与启动日志");
        c.path = index;
        c.x = x;
        c.z = z;
        counts[index].increment();
        return stream;
    }

    static volatile java.lang.invoke.MethodHandle overlay;
    static final LongAdder updates = new LongAdder();

    public static void bindBackground(java.lang.invoke.MethodHandle method) {
        overlay = method;
    }

    public static void ground(
            boolean ok,
            Object old,
            Object level,
            Object at,
            Object material,
            Object set,
            int depth,
            boolean wet)
            throws Throwable {
        if (wet && depth == 0) return; // The patch may convert its top cell to water.
        advance(ok, old, level, at, material, set, true);
    }

    public static void background(
            boolean ok, Object old, Object level, Object at, Object replacement, Object feature)
            throws Throwable {
        advance(ok, old, level, at, replacement, feature, false);
    }

    private static void advance(
            boolean ok,
            Object old,
            Object level,
            Object at,
            Object replacement,
            Object feature,
            boolean ground)
            throws Throwable {
        if (ok || (old != ore && old != deep && old != lapis && old != deepLapis)) return;
        Context c = LOCAL.get();
        if (c == null || c.layer == 0 || (c.layer == 3) != ground || overlay == null) return;
        if ((boolean) overlay.invokeExact(old, level, at, replacement, feature, c.layer, c.x, c.z))
            updates.increment();
    }

    static volatile java.lang.invoke.MethodHandle sink;
    static Object ore, deep, debris, lapis, deepLapis;

    public static void bindLapis(Object a, Object b) {
        lapis = a;
        deepLapis = b;
    }

    static LongAdder[] counters() {
        return java.util.stream.IntStream.range(0, 8)
                .mapToObj(n -> new LongAdder())
                .toArray(LongAdder[]::new);
    }

    static final LongAdder[] stored = counters();

    public static void bind(Object d, Object dd, Object a, java.lang.invoke.MethodHandle h) {
        ore = d;
        deep = dd;
        debris = a;
        sink = h;
    }

    public static void leave() {
        Context c = LOCAL.get();
        if (c != null) {
            c.path = -1;
            c.layer = 0;
        }
    }

    public static void written(Object old, Object owner, Object pos, Object state)
            throws Throwable {
        if (old == state || sink == null) return;
        boolean clear =
                old == ore || old == deep || old == debris || old == lapis || old == deepLapis;
        if (!clear
                && state != ore
                && state != deep
                && state != debris
                && state != lapis
                && state != deepLapis) return;
        Context c = LOCAL.get();
        int i = c == null ? -1 : c.path;
        if (!clear && i < 0 && (state == lapis || state == deepLapis)) {
            // A piston finishing an already recorded move is not a new placement source.
            int ignored = (int) sink.invokeExact(old, owner, pos, state, -2, 0, 0);
            return;
        }
        if (!clear
                && (i < 0
                        || !(i < 4
                                ? state == ore || state == deep
                                : i < 6 ? state == debris : state == lapis || state == deepLapis)))
            return;
        int r =
                (int)
                        sink.invokeExact(
                                old,
                                owner,
                                pos,
                                state,
                                clear ? -1 : i,
                                c == null ? 0 : c.x,
                                c == null ? 0 : c.z);
        if (r > 0) stored[i].increment();
    }

    static Object xorOf(Context c, long lo, long hi) throws Exception {
        return c.xor.newInstance(lo, hi);
    }
}
