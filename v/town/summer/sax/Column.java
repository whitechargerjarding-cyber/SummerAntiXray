package town.summer.sax;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.Supplier;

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
    // 洞穴整列通常有八个需要编码的段。短列不额外查表。
    private static final int RECHECK_AFTER = 4;

    boolean matches(byte[] bytes, int min, int count, int[] records) {
        return hosts == records && minimum == min && slices.length == count && Arrays.equals(raw, bytes);
    }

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
        int maskStart, maskEnd, headerBytes;
        volatile long[] airGroups;
        volatile short[] rockRows;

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

    private final boolean measure;

    Column(byte[] bytes, int min, int[] mask, int[] hosts, int sectionCount) {
        this(bytes, min, mask, hosts, sectionCount, true);
    }

    Column(byte[] bytes, int min, int[] mask, int[] hosts, int sectionCount, boolean measure) {
        this(bytes, min, mask, hosts, sectionCount, measure, null);
    }

    // 只复用整列的公共隐藏结果。重发时的玩家公开状态仍由 Projection 逐连接复核。
    Column(byte[] bytes, int min, int[] mask, int[] hosts, int sectionCount,
            boolean measure, Supplier<Column> completed) {
        this.measure = measure;
        if (sectionCount < 1 || sectionCount > 64) throw new IllegalArgumentException("height");
        this.hosts = hosts;
        raw = bytes;
        minimum = min;
        ByteBuffer input = ByteBuffer.wrap(bytes);
        Section[] decoded = new Section[sectionCount];
        int encoded = 0;
        Column ready = null;
        IntArrayList positions = IntArrayList.wrap(TEMP.get().positions, 0);
        ByteArrayOutputStream out = null;
        int last = 0, n = 0;
        while (n < sectionCount) {
            int header = input.position();
            ChunkLayout.skipCounters(input);
            int from = input.position();
            Section sec = decoded[n] = new Section(input, 4096, 8, mask);
            sec.headerBytes = from - header;
            if (sec.check && (sec.ids != null || containsTarget(sec, mask))) {
                encoded++;
                if (completed != null && encoded == RECHECK_AFTER + 1) {
                    ready = matching(completed, sectionCount);
                    if (ready != null) break;
                }
                if (measure) ProjectionStats.scanned.increment();
                if (out == null) out = output(bytes.length);
                out.write(bytes, last, from - last);
                sec.maskStart = out.size();
                encode(sec, n, mask, positions, out, null);
                sec.maskEnd = out.size();
                last = input.position();
            } else {
                if (measure) ProjectionStats.skipped.increment();
                sec.maskStart = from + (out == null ? 0 : out.size() - last);
                sec.maskEnd = sec.maskStart + input.position() - from;
            }
            skipBiomes(input);
            n++;
        }
        if (ready == null) {
            ChunkLayout.checkTail(input);
            // 另一条连接可能刚编完。复制整列和矿位数组前，再核对一次完整快照。
            if (completed != null && encoded > RECHECK_AFTER) ready = matching(completed, sectionCount);
        }
        if (ready != null) {
            slices = ready.slices;
            ores = ready.ores;
            masked = ready.masked;
            return;
        }
        slices = decoded;
        ores = positions.isEmpty() ? EMPTY : positions.toIntArray();
        if (out != null) {
            out.write(bytes, last, bytes.length - last);
            masked = out.toByteArray();
        } else masked = raw;
    }

    private Column matching(Supplier<Column> completed, int sectionCount) {
        Column candidate = completed.get();
        return candidate != null && candidate.matches(raw, minimum, sectionCount, hosts) ? candidate : null;
    }

    private boolean containsTarget(Section sec, int[] mask) {
        for (int i = 0; i < 4096; i++) if (mask[sec.get(raw, i)] != 0) return true;
        return false;
    }

    // Same-connection resend only. Reuse all unchanged encoded slices verbatim.
    byte[] withVisible(int[] mask, it.unimi.dsi.fastutil.ints.IntSet visible) {
        return project(mask, visible, null);
    }

    byte[] project(int[] mask, it.unimi.dsi.fastutil.ints.IntSet visible, BitSet[] caves) {
        long select = 0;
        if (caves != null) {
            for (int i = 0; i < caves.length; i++)
                if (caves[i] != null && !caves[i].isEmpty()) select |= 1L << i;
        }
        if (select == 0 && visible.isEmpty()) return masked;
        for (var it = visible.iterator(); it.hasNext(); ) select |= 1L << (it.nextInt() >>> 12);
        ByteArrayOutputStream out = output(masked.length);
        int last = 0;
        while (select != 0) {
            int n = Long.numberOfTrailingZeros(select);
            select &= select - 1;
            Section sec = slices[n];
            if (sec.maskEnd == 0) throw new IllegalStateException("missing projected section");
            BitSet fill = caves == null || n >= caves.length ? null : caves[n];
            if (fill == null || fill.isEmpty()) {
                out.write(masked, last, sec.maskStart - last);
                encode(sec, n, mask, null, out, visible);
            } else {
                // 只改非空气计数。后续的流体计数、生物群系和未改段保持原始字节。
                int head = sec.maskStart - sec.headerBytes;
                out.write(masked, last, head - last);
                int count = (masked[head] & 255) << 8 | (masked[head + 1] & 255);
                count += fill.cardinality();
                if (count > 4096) throw new IllegalArgumentException("cave section count");
                out.write(count >>> 8);
                out.write(count);
                out.write(masked, head + 2, sec.headerBytes - 2);
                encode(sec, n, mask, null, out, visible, fill);
            }
            last = sec.maskEnd;
        }
        out.write(masked, last, masked.length - last);
        return out.toByteArray();
    }

    private static final ThreadLocal<int[]> PAIRS = ThreadLocal.withInitial(() -> new int[256]);

    private static final int ORDINARY_PAIR = 1 << 8;

    // 仅当四对方块都已映射且不含矿时整组写入。合法的 0xffffffff 也安全回退到逐对路径。
    private static int mappedPairs(int word, int[] table) {
        int a = table[word >>> 24];
        int b = table[(word >>> 16) & 255];
        int c = table[(word >>> 8) & 255];
        int d = table[word & 255];
        if ((a & b & c & d & ORDINARY_PAIR) == 0) return -1;
        return (a << 24) | ((b & 255) << 16) | ((c & 255) << 8) | (d & 255);
    }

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
            // 普通格按整字翻译。天然背景和目标矿位仍按坐标顺序处理。
            if ((j & 7) == 0 && next >= index + 16) {
                long word = (long) WORD.get(raw, sec.start + j);
                int lo = mappedPairs((int) word, table);
                int hi = lo == -1 ? -1 : mappedPairs((int) (word >>> 32), table);
                if (hi != -1) {
                    WORD.set(packed, j, ((long) hi << 32) | (lo & 0xffffffffL));
                    j += 7;
                    continue;
                }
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
            int pair = 0, flags = 0;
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
            if (!positional) {
                if (flags == 0) table[key] = pair | ORDINARY_PAIR;
                else if (pos != null) table[key] = pair | flags;
            }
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
        encode(sec, section, mask, pos, out, visible, null);
    }

    private void encode(Section sec, int section, int[] mask, IntArrayList pos,
            ByteArrayOutputStream out, it.unimi.dsi.fastutil.ints.IntSet visible, BitSet fill) {
        long started = System.nanoTime();
        if (fill == null && sec.width == 4) {
            int n = pos == null ? 0 : pos.size();
            if (compact(sec, section, mask, pos, out, visible)) {
                if (measure) ProjectionStats.encodeNs.add(System.nanoTime() - started);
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
                if (fill == null && input == 0 && remap != null && remap[0] != 0) {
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
            boolean filled = fill != null && fill.get(i);
            if (!filled && remap != null && remap[key] != 0) {
                values[i] = remap[key] - 1;
                continue;
            }
            int id = sec.ids == null ? key : sec.ids[key];

            int index = section * 4096 + i;
            if (filled) {
                if (!CaveMask.air(id)) throw new IllegalStateException("non-air cave mask");
                id = CaveMask.filler(minimum + section * 16);
            }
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
            if (remap != null && !target && !filled) remap[key] = slot + 1;
            values[i] = slot;
        }
        if (size == 1) {
            out.write(0);
            put(out, order[0]);
            ChunkLayout.writeLength(out, 0);
            if (measure) ProjectionStats.encodeNs.add(System.nanoTime() - started);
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
        if (measure) ProjectionStats.encodeNs.add(System.nanoTime() - started);
    }

    private volatile OreSurface surface;

    OreSurface surface(Object[] shapes) {
        OreSurface current = surface;
        if (current != null) return current;
        // 同时到达的两个区域可以独立计算，坐标和面标志始终成对发布。
        current = OreSurface.shared(this, shapes);
        surface = current;
        return current;
    }

    int state(int index, Int2IntOpenHashMap[] edits) {
        int section = index >>> 12;
        if (edits != null && section < edits.length && edits[section] != null) {
            int value = edits[section].getOrDefault(index, -1);
            if (value >= 0) return value;
        }
        return state(index);
    }

    // 仅用于主动诊断。检查实际编码后的调色板，不从已公开集合反推结果。
    static int readState(byte[] packet, int index) {
        ByteBuffer data = ByteBuffer.wrap(packet);
        for (int section = 0; section <= (index >>> 12); section++) {
            ChunkLayout.skipCounters(data);
            Section blocks = new Section(data, 4096, 8, null);
            if (section == (index >>> 12)) return blocks.get(packet, index & 4095);
            skipBiomes(data);
        }
        throw new IllegalArgumentException("section index");
    }

    int state(int index) {
        int s = index >>> 12;
        return s < slices.length ? slices[s].get(raw, index & 4095) : -1;
    }
}
