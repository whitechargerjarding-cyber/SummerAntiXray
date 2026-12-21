package town.summer.sax;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Reads packed values on demand without expanding ordinary sections. */
final class Column {
    private static final ThreadLocal<int[]> SLOTS = ThreadLocal.withInitial(() -> new int[4096]);
    private static final java.lang.invoke.VarHandle WORD =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(
                    long[].class, java.nio.ByteOrder.BIG_ENDIAN);
    private static final ThreadLocal<byte[]> PACKED =
            ThreadLocal.withInitial(() -> new byte[16384]);
    final byte[] raw, masked;
    final Section[] slices;
    final int[] ores;
    final int minimum;
    static final int[] EMPTY = new int[0];

    static int read(ByteBuffer in) {
        int result = 0;
        for (int i = 0; i < 35; i += 7) {
            int b = in.get() & 255;
            result |= (b & 127) << i;
            if (b < 128) return result;
        }
        throw new IllegalArgumentException("varint");
    }

    static void put(ByteArrayOutputStream out, int v) {
        while (v >= 128) {
            out.write(v | 128);
            v >>>= 7;
        }
        out.write(v);
    }

    static final class Section {
        final int width, per, start;
        final int[] ids;
        final boolean check;
        int maskStart, maskEnd;

        Section(ByteBuffer in, int count, int localMax, int[] mask) {
            width = in.get() & 255;
            if (width > 32) throw new IllegalArgumentException("bits");
            per = width == 0 ? 0 : 64 / width;
            boolean possible = width > localMax;
            if (possible) ids = null;
            else {
                int size = width == 0 ? 1 : read(in);
                if (size < 1 || size > (1 << width)) throw new IllegalArgumentException("palette");
                ids = new int[size];
                for (int i = 0; i < size; i++) {
                    int id = read(in);
                    ids[i] = id;
                    if (mask != null && mask[id] != 0) possible = true;
                }
            }
            check = possible;
            int words = width == 0 ? 0 : (count + per - 1) / per;
            ChunkLayout.checkLength(in, words);
            start = in.position();
            in.position(start + 8 * words);
        }

        int get(byte[] data, int i) {
            int v = slot(data, i);
            return ids == null ? v : ids[v];
        }

        int slot(byte[] data, int i) {
            if (width == 0) return 0;
            int j = start + (i / per) * 8;
            long word = (long) WORD.get(data, j);
            int v = (int) ((word >>> ((i % per) * width)) & ((1L << width) - 1));
            return v;
        }
    }

    // Biomes are copied intact. Consume the palette and packed words without building an index.
    private static void skipBiomes(ByteBuffer in) {
        int width = in.get() & 255;
        if (width > 32) throw new IllegalArgumentException("biome bits");
        if (width == 0) {
            read(in);
            ChunkLayout.checkLength(in, 0);
            return;
        }
        if (width <= 3) {
            int size = read(in);
            if (size < 1 || size > (1 << width))
                throw new IllegalArgumentException("biome palette");
            for (int i = 0; i < size; i++) read(in);
        }
        int per = 64 / width;
        int words = (64 + per - 1) / per;
        ChunkLayout.checkLength(in, words);
        in.position(in.position() + 8 * words);
    }

    // No shared ownership: only the exact-length copy is published to a Column or packet.
    private static final ThreadLocal<ByteArrayOutputStream> OUTPUT =
            ThreadLocal.withInitial(() -> new ByteArrayOutputStream(32768));

    private static ByteArrayOutputStream output(int size) {
        if (size > 131072) return new ByteArrayOutputStream(size);
        var out = OUTPUT.get();
        out.reset();
        return out;
    }

    // Working storage is confined to a single, non-recursive encode. Large
    // player-built ore columns may grow their own list, never the thread local.
    private static final class Scratch {
        final int[] positions = new int[768], palette = new int[256], remap = new int[256];
        final Int2IntOpenHashMap ids = new Int2IntOpenHashMap(64);

        Scratch() {
            ids.defaultReturnValue(-1);
        }
    }

    private static final ThreadLocal<Scratch> TEMP = ThreadLocal.withInitial(Scratch::new);
    final int[] hosts;

    Column(byte[] bytes, int min, int[] mask, int[] hosts, int sectionCount) {
        if (sectionCount < 1 || sectionCount > 64) throw new IllegalArgumentException("height");
        this.hosts = hosts;
        raw = bytes;
        minimum = min;
        ByteBuffer input = ByteBuffer.wrap(bytes);
        slices = new Section[sectionCount];
        IntArrayList positions = IntArrayList.wrap(TEMP.get().positions, 0);
        ByteArrayOutputStream out = null;
        int last = 0, n = 0;
        while (n < sectionCount) {
            ChunkLayout.skipCounters(input);
            int from = input.position();
            Section sec = slices[n] = new Section(input, 4096, 8, mask);
            if (sec.check && (sec.ids != null || containsTarget(sec, mask))) {
                SummerAntiXray.scanned.increment();
                if (out == null) out = output(bytes.length);
                out.write(bytes, last, from - last);
                sec.maskStart = out.size();
                encode(sec, n, mask, positions, out, null);
                sec.maskEnd = out.size();
                last = input.position();
            } else SummerAntiXray.skipped.increment();
            skipBiomes(input);
            n++;
        }
        ChunkLayout.checkTail(input);
        ores = positions.isEmpty() ? EMPTY : positions.toIntArray();
        if (out != null) {
            out.write(bytes, last, bytes.length - last);
            masked = out.toByteArray();
        } else masked = raw;
    }

    private boolean containsTarget(Section sec, int[] mask) {
        for (int i = 0; i < 4096; i++) if (mask[sec.get(raw, i)] != 0) return true;
        return false;
    }

    // Same-connection resend only. Reuse all unchanged encoded slices verbatim.
    byte[] withVisible(int[] mask, it.unimi.dsi.fastutil.ints.IntSet visible) {
        if (visible.isEmpty()) return masked;
        long select = 0;
        for (var it = visible.iterator(); it.hasNext(); ) select |= 1L << (it.nextInt() >>> 12);
        ByteArrayOutputStream out = output(masked.length);
        int last = 0;
        while (select != 0) {
            int n = Long.numberOfTrailingZeros(select);
            select &= select - 1;
            Section sec = slices[n];
            if (sec.maskEnd == 0) throw new IllegalStateException("missing projected section");
            out.write(masked, last, sec.maskStart - last);
            encode(sec, n, mask, null, out, visible);
            last = sec.maskEnd;
        }
        out.write(masked, last, masked.length - last);
        return out.toByteArray();
    }

    private static final ThreadLocal<int[]> PAIRS = ThreadLocal.withInitial(() -> new int[256]);

    // Four-bit sections dominate normal caves. Translate two slots at once,
    // in logical order from the low end of each big-endian word. Cached pairs
    // carry two target flags. Positional backgrounds and disclosures bypass them.
    private boolean compact(
            Section sec,
            int section,
            int[] mask,
            IntArrayList pos,
            ByteArrayOutputStream out,
            it.unimi.dsi.fastutil.ints.IntSet visible) {
        int[] table = PAIRS.get(), order = SLOTS.get();
        Arrays.fill(table, 0);
        int size = 0;
        byte[] packed = PACKED.get();
        int base = section << 12;
        int cursor = Hosts.find(hosts, base);
        if (cursor < 0) cursor = ~cursor;
        int next =
                hosts != null && cursor < hosts.length
                        ? hosts[cursor] & Hosts.INDEX
                        : Integer.MAX_VALUE;
        for (int j = 0; j < 2048; j++) {
            int offset = j ^ 7, index = base + (j << 1);
            // A zero word represents sixteen copies of palette slot 0. Skip it only
            // after the ordinary pair is mapped and no positional host falls in it.
            if ((j & 7) == 0
                    && table[0] != 0
                    && (table[0] & 1536) == 0
                    && next >= index + 16
                    && (long) WORD.get(raw, sec.start + j) == 0L) {
                WORD.set(packed, j, (table[0] & 255) * 0x0101010101010101L);
                j += 7;
                continue;
            }
            int key = raw[sec.start + offset] & 255;
            boolean positional = next <= index + 1;
            int mapped = positional ? 0 : table[key];
            if (mapped != 0) {
                packed[offset] = (byte) mapped;
                if ((mapped & 512) != 0) pos.add(index);
                if ((mapped & 1024) != 0) pos.add(index + 1);
                continue;
            }
            int pair = 0, flags = 256;
            for (int part = 0; part < 2; part++) {
                int id = sec.ids[(key >>> (part * 4)) & 15];
                int cover = mask[id];
                if (cover != 0) {
                    flags |= 512 << part;
                    if (pos != null) pos.add(index + part);
                    if (visible == null || !visible.contains(index + part)) {
                        id = next == index + part ? Hosts.cover(hosts, next, id, cover) : cover;
                    }
                }
                if (next == index + part) {
                    cursor += 2;
                    next = cursor < hosts.length ? hosts[cursor] & Hosts.INDEX : Integer.MAX_VALUE;
                }
                int slot = 0;
                while (slot < size && order[slot] != id) slot++;
                if (slot == size) {
                    if (size == 16) return false;
                    order[size++] = id;
                }
                pair |= slot << (4 * part);
            }
            if (!positional && (pos != null || flags == 256)) table[key] = pair | flags;
            packed[offset] = (byte) pair;
        }
        if (size == 1) {
            out.write(0);
            put(out, order[0]);
            ChunkLayout.writeLength(out, 0);
        } else {
            out.write(4);
            put(out, size);
            for (int i = 0; i < size; i++) put(out, order[i]);
            ChunkLayout.writeLength(out, 256);
            out.write(packed, 0, 2048);
        }
        return true;
    }

    private void encode(
            Section sec,
            int section,
            int[] mask,
            IntArrayList pos,
            ByteArrayOutputStream out,
            it.unimi.dsi.fastutil.ints.IntSet visible) {
        long started = System.nanoTime();
        if (sec.width == 4) {
            int n = pos == null ? 0 : pos.size();
            if (compact(sec, section, mask, pos, out, visible)) {
                SummerAntiXray.encodeNs.add(System.nanoTime() - started);
                return;
            }
            // Per-position hosts grew the palette beyond sixteen entries.
            if (pos != null) pos.size(n);
        }
        // Canonical local palette by first appearance. Never reuse local IDs as global state IDs.
        var tmp = TEMP.get();
        // Local palettes normally collapse to very few entries. Build the
        // canonical order once per distinct slot, with no per-section map.
        Int2IntOpenHashMap ids = sec.ids == null ? tmp.ids : null;
        if (ids != null) ids.clear();
        int[] order = tmp.palette;
        int size = 0;
        int[] values = SLOTS.get();
        // Repeated IDs in a local palette only require one hash lookup per distinct slot.
        int[] remap = sec.ids == null ? null : tmp.remap;
        if (remap != null) Arrays.fill(remap, 0, sec.ids.length, 0);
        int offset = sec.start, left = sec.width == 0 ? 4096 : 0;
        long input = 0, field = (1L << sec.width) - 1;
        for (int i = 0; i < 4096; i++) {
            // Entries never straddle a word. Discard padding before loading the next one.
            if (left == 0) {
                input = (long) WORD.get(raw, offset);
                offset += 8;
                left = sec.per;
                // The most common stone and air words use local palette slot zero.
                // A positional target is never in remap, even on selective resend.
                if (input == 0 && remap != null && remap[0] != 0) {
                    int end = Math.min(4096, i + left);
                    Arrays.fill(values, i, end, remap[0] - 1);
                    i = end - 1;
                    left = 0;
                    continue;
                }
            }
            int key = (int) (input & field);
            input >>>= sec.width;
            left--;
            if (remap != null && remap[key] != 0) {
                values[i] = remap[key] - 1;
                continue;
            }
            int id = sec.ids == null ? key : sec.ids[key];

            int index = section * 4096 + i;
            int cover = mask[id];
            boolean target = cover != 0;
            if (target) {
                if (pos != null) pos.add(index);
                if (visible == null || !visible.contains(index))
                    id = Hosts.cover(hosts, index, id, cover);
            }
            int slot;
            if (ids == null) {
                slot = 0;
                while (slot < size && order[slot] != id) slot++;
                if (slot == size) slot = -1;
            } else slot = ids.get(id);
            if (slot < 0) {
                if (size == order.length) order = Arrays.copyOf(order, 4096);
                slot = size++;
                order[slot] = id;
                if (ids != null) ids.put(id, slot);
            }
            // Every target requires its own position, host and disclosure check.
            if (remap != null && !target) remap[key] = slot + 1;
            values[i] = slot;
        }
        if (size == 1) {
            out.write(0);
            put(out, order[0]);
            ChunkLayout.writeLength(out, 0);
            SummerAntiXray.encodeNs.add(System.nanoTime() - started);
            return;
        }
        boolean direct = size > 256;
        // A partially disclosed local palette can grow from 256 to 257 states.
        int bits =
                direct
                        ? 32 - Integer.numberOfLeadingZeros(mask.length - 1)
                        : Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1));
        out.write(bits);
        if (!direct) {
            put(out, size);
            for (int i = 0; i < size; i++) put(out, order[i]);
        }
        int per = 64 / bits, used = 0;
        byte[] packed = PACKED.get();
        if (bits == 4) {
            for (int i = 0; i < 4096; i += 16) {
                long word = 0;
                for (int j = 15; j >= 0; j--) word = (word << 4) | values[i + j];
                WORD.set(packed, used, word);
                used += 8;
            }
        } else
            for (int i = 0; i < 4096; i += per) {
                long word = 0;
                for (int j = 0; j < per && i + j < 4096; j++) {
                    int slot = values[i + j];
                    word |= (long) (direct ? order[slot] : slot) << (j * bits);
                }
                WORD.set(packed, used, word);
                used += 8;
            }
        ChunkLayout.writeLength(out, used / 8);
        out.write(packed, 0, used);
        SummerAntiXray.encodeNs.add(System.nanoTime() - started);
    }

    // Shared lazy coarse filter. Edge cells always use the live per-view neighbor check.
    private volatile int[] surface;
    private volatile byte[] sharedFaces;

    // Only immutable, unedited columns use this mask. Keep boundary faces open
    // until the per-connection neighbour check; never share disclosure decisions.
    byte[] faces(Object[] shapes) {
        byte[] f = sharedFaces;
        if (f != null) return f;
        int[] candidates = exposed(shapes);
        f = new byte[candidates.length];
        for (int n = 0; n < f.length; n++) {
            int i = candidates[n], bits = 0;
            if ((i & 15) == 0 || shapes[state(i - 1)] != null) bits |= 1;
            if ((i & 15) == 15 || shapes[state(i + 1)] != null) bits |= 2;
            if (i < 256 || shapes[state(i - 256)] != null) bits |= 4;
            if (i >= (slices.length << 12) - 256 || shapes[state(i + 256)] != null) bits |= 8;
            if ((i & 240) == 0 || shapes[state(i - 16)] != null) bits |= 16;
            if ((i & 240) == 240 || shapes[state(i + 16)] != null) bits |= 32;
            f[n] = (byte) bits;
        }
        return sharedFaces = f;
    }

    int[] exposed(Object[] shapes) {
        int[] cached = surface;
        if (cached != null) return cached;
        if (ores.length == 0) return EMPTY;
        var list = IntArrayList.wrap(TEMP.get().positions, 0);
        for (int i : ores) {
            int x = i & 15, z = (i >>> 4) & 15, y = i >>> 8;
            if (x == 0
                    || x == 15
                    || z == 0
                    || z == 15
                    || y == 0
                    || y == slices.length * 16 - 1
                    || shapes[state(i - 1)] != null
                    || shapes[state(i + 1)] != null
                    || shapes[state(i - 16)] != null
                    || shapes[state(i + 16)] != null
                    || shapes[state(i - 256)] != null
                    || shapes[state(i + 256)] != null) list.add(i);
        }
        return surface = list.size() == ores.length ? ores : list.toIntArray();
    }

    int state(int index) {
        int s = index >>> 12;
        return s < slices.length ? slices[s].get(raw, index & 4095) : -1;
    }
}
