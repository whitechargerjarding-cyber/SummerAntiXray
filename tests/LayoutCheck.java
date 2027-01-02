package town.summer.sax;

import it.unimi.dsi.fastutil.ints.IntSet;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

final class LayoutCheck {
    private static void reject(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted malformed section");
    }

    // 调色板顺序与真实 ID 不同。每个双格重复八次，覆盖两格中任一格为矿的情形。
    private static void repeatedPairs() {
        int[] palette = {45, 23, 17, 8};
        int[] mask = new int[64];
        mask[17] = 4;
        int[] expected = new int[4096];
        var out = new ByteArrayOutputStream();
        ChunkLayout.writeCounters(out, expected.length);
        out.write(4);
        Column.put(out, palette.length);
        for (int id : palette) Column.put(out, id);
        ChunkLayout.writeLength(out, 256);
        for (int word = 0; word < 256; word++) {
            int first = (word >> 4) & 3, second = (word >> 2) & 3;
            for (int pair = 0; pair < 8; pair++) {
                out.write(first | (second << 4));
                int i = word * 16 + pair * 2;
                expected[i] = palette[first];
                expected[i + 1] = palette[second];
            }
        }
        out.write(0);
        out.write(1);
        ChunkLayout.writeLength(out, 0);

        int recorded = 9 * 16 + 1;
        int shown = recorded + 2;
        int[] hosts = {recorded, (17 << 16) | 39};
        var column = new Column(out.toByteArray(), 0, mask, hosts, 1, false);
        byte[] partial = column.withVisible(mask, IntSet.of(shown));
        int ores = 0;
        for (int i = 0; i < expected.length; i++) {
            int original = expected[i], hidden = original;
            if (original == 17) {
                assert column.ores[ores++] == i;
                hidden = i == recorded ? 39 : 4;
            }
            assert column.state(i) == original;
            assert Column.readState(column.masked, i) == hidden : i;
            assert Column.readState(partial, i) == (i == shown ? original : hidden) : i;
        }
        assert ores == 1024 && column.ores.length == ores;
    }

    // 表项升温后同时覆盖混排、全 0xff、包含目标和仅恢复一个目标的情况。
    private static void mixedPairs(boolean overflow) {
        var out = new ByteArrayOutputStream();
        ChunkLayout.writeCounters(out, 4096);
        out.write(4);
        Column.put(out, 16);
        for (int slot = 0; slot < 16; slot++) Column.put(out, 1 + slot);
        ChunkLayout.writeLength(out, 256);
        int[] expected = new int[4096];
        // 交换最先出现的槽位。合并背景后，混排普通字仍需要真实重映射。
        long first = overflow ? 0xfedcba9876543210L : 0xfedcba9876543120L;
        long[] patterns = {first, -1L, 0x42fc6793158baedeL, 0xe9f01013bb36740dL};
        for (int word = 0; word < 256; word++) {
            long value = patterns[word % patterns.length];
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (value >>> shift));
            for (int cell = 0; cell < 16; cell++)
                expected[word * 16 + cell] = 1 + (int) (value >>> (4 * cell) & 15);
        }
        out.write(0);
        out.write(1);
        ChunkLayout.writeLength(out, 0);
        int[] mask = new int[64];
        mask[1] = overflow ? 33 : 2;
        var col = new Column(out.toByteArray(), 0, mask, null, 1, false);
        byte[] partial = col.withVisible(mask, IntSet.of(64));
        int ore = 0;
        for (int i = 0; i < expected.length; i++) {
            int projected = expected[i] == 1 ? mask[1] : expected[i];
            if (expected[i] == 1) assert col.ores[ore++] == i;
            assert Column.readState(col.masked, i) == projected : i;
            assert Column.readState(partial, i) == (i == 64 ? 1 : projected) : i;
        }
        assert ore == col.ores.length;
    }

    // 第 4095 格才出现独立宿主时，四位表在最后一对才溢出。
    // 五位输入的零号槽是矿石，整字为零也要逐格处理公开状态。
    private static void paletteBoundary(int bits, boolean recorded) {
        int[] mask = new int[64];
        mask[17] = 16;
        int ordinary = bits == 4 ? 15 : 16;
        int[] slots = new int[4096];
        for (int i = 0; i < slots.length; i++) slots[i] = i % (ordinary + 1);
        java.util.Arrays.fill(slots, 0, 48, 0);
        slots[4091] = 0;
        slots[4092] = 0;
        slots[4095] = 0;
        var out = new ByteArrayOutputStream();
        ChunkLayout.writeCounters(out, 4096);
        out.write(bits);
        Column.put(out, ordinary + 1);
        Column.put(out, 17);
        for (int i = 1; i <= ordinary; i++) Column.put(out, i);
        int per = 64 / bits;
        ChunkLayout.writeLength(out, (4095 / per) + 1);
        for (int i = 0; i < slots.length; i += per) {
            long word = 0;
            for (int j = 0; j < per && i + j < slots.length; j++)
                word |= (long) slots[i + j] << (j * bits);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (word >>> shift));
        }
        var tail = new ByteArrayOutputStream();
        tail.write(0);
        Column.put(tail, 7);
        ChunkLayout.writeLength(tail, 0);
        ChunkLayout.writeCounters(tail, 4096);
        tail.write(0);
        Column.put(tail, 41);
        ChunkLayout.writeLength(tail, 0);
        tail.write(0);
        Column.put(tail, 11);
        ChunkLayout.writeLength(tail, 0);
        out.writeBytes(tail.toByteArray());

        int[] hosts = recorded ? new int[]{4095, (17 << 16) | 39} : null;
        var column = new Column(out.toByteArray(), -64, mask, hosts, 2, false);
        int n = 0;
        for (int i = 0; i < slots.length; i++)
            if (slots[i] == 0) assert column.ores[n++] == i;
        assert n == column.ores.length;
        for (int shown : new int[]{-1, 11, 12, 4091, 4092, -1}) {
            byte[] bytes = shown < 0 ? column.masked : column.withVisible(mask, IntSet.of(shown));
            ByteBuffer in = ByteBuffer.wrap(bytes);
            ChunkLayout.skipCounters(in);
            int width = in.get() & 255;
            int states = 16 + (recorded ? 1 : 0) + (shown >= 0 ? 1 : 0);
            assert width == (states == 16 ? 4 : 5);
            assert Column.read(in) == states;
            int[] palette = new int[states];
            for (int i = 0; i < states; i++) palette[i] = Column.read(in);
            int group = 64 / width;
            ChunkLayout.checkLength(in, 4095 / group + 1);
            long word = 0;
            for (int i = 0; i < slots.length; i++) {
                if (i % group == 0) word = in.getLong();
                int expected = slots[i];
                if (expected == 0) expected = i == shown ? 17 : recorded && i == 4095 ? 39 : 16;
                assert palette[(int) word & ((1 << width) - 1)] == expected : i;
                word >>>= width;
            }
            assert in.equals(ByteBuffer.wrap(tail.toByteArray()));
        }
    }

    private static byte[] columnBytes(int sections, int floor) {
        var output = new ByteArrayOutputStream();
        for (int s = 0; s < sections; s++) {
            ChunkLayout.writeCounters(output, 4096);
            output.write(4);
            Column.put(output, 2);
            Column.put(output, s == sections - 1 ? floor : 5);
            Column.put(output, 17);
            ChunkLayout.writeLength(output, 256);
            for (int i = 0; i < 2048; i++) output.write(i == 7 ? 1 : 0);
            output.write(0);
            Column.put(output, 1);
            ChunkLayout.writeLength(output, 0);
        }
        return output.toByteArray();
    }

    // 先完成的连接可能拿到了上一版地形。即使前几段相同，整列不一致也不能复用。
    private static void concurrentColumns() {
        int[] mask = new int[64];
        mask[17] = 4;
        int last = 5 << 12;
        int[] hosts = {last, (17 << 16) | 26};
        byte[] bytes = columnBytes(6, 42);
        var winner = new Column(bytes, -64, mask, hosts, 6, false);
        int[] calls = {0};
        var copy = new Column(bytes.clone(), -64, mask, hosts, 6, false, () -> {
            calls[0]++;
            return winner;
        });
        assert calls[0] == 1 && copy.slices == winner.slices;
        assert copy.ores == winner.ores && copy.masked == winner.masked;
        assert copy.ores.length == 6 && copy.ores[5] == last;
        assert Column.readState(copy.withVisible(mask, IntSet.of(last)), last) == 17;
        assert Column.readState(winner.masked, last) == 26;
        assert Column.readState(copy.masked, last + 1) == 42;
        var changed = new Column(columnBytes(6, 43), -64, mask, hosts, 6, false, () -> winner);
        assert Column.readState(changed.masked, last + 1) == 43;
        int[] other = {last, (17 << 16) | 27};
        var updated = new Column(bytes, -64, mask, other, 6, false, () -> winner);
        assert Column.readState(updated.masked, last) == 27;
        // 另一列直到最后一次查表才完成。普通方块或天然记录改变时仍须使用本列。
        calls[0] = 0;
        var late = new Column(bytes.clone(), -64, mask, hosts, 6, false,
                () -> ++calls[0] == 1 ? null : winner);
        assert calls[0] == 2 && late.masked == winner.masked;
        assert late.slices == winner.slices && late.ores == winner.ores;
        assert Column.readState(late.withVisible(mask, IntSet.of(last)), last) == 17;
        assert Column.readState(winner.masked, last) == 26;
        calls[0] = 0;
        var different = new Column(bytes, -64, mask, hosts, 6, false,
                () -> ++calls[0] == 1 ? changed : updated);
        assert calls[0] == 2 && different.slices != updated.slices;
        assert java.util.Arrays.equals(winner.masked, different.masked);
        assert java.util.Arrays.equals(winner.ores, different.ores);
        var higher = new Column(bytes, 0, mask, hosts, 6, false, () -> winner);
        assert higher.slices != winner.slices && higher.minimum == 0;
        var truncated = java.util.Arrays.copyOf(bytes, bytes.length - 1);
        try {
            new Column(truncated, -64, mask, hosts, 6, false, () -> winner);
            throw new AssertionError("stale snapshot hid truncated input");
        } catch (java.nio.BufferUnderflowException expected) {
            // 缺少最后一个生物群系字节。
        }
        new Column(columnBytes(4, 42), 0, mask, null, 4, false, () -> {
            throw new AssertionError("short column polled cache");
        });
    }

    private static void reuseAfterGrowth() {
        int[] mask = new int[64];
        mask[17] = 4;
        for (int height : new int[]{24, 64}) {
            byte[] input = columnBytes(height, 42);
            int last = (height - 1) << 12;
            var column = new Column(input, -64, mask, null, height, false);
            byte[] masked = column.masked.clone();
            byte[] partial = column.withVisible(mask, IntSet.of(0, last));
            byte[] saved = partial.clone();
            assert masked.length > 32768;
            assert Column.readState(masked, last) == 4;
            assert Column.readState(partial, 0) == 17;
            assert Column.readState(partial, 4096) == 4;
            assert Column.readState(partial, last) == 17;
            assert Column.readState(partial, last + 1) == 42;

            var ordinary = new Column(input, -64, new int[64], null, height, false);
            assert ordinary.masked == input && ordinary.ores.length == 0;
            var small = new Column(columnBytes(1, 43), 0, mask, null, 1, false);
            assert Column.readState(small.masked, 1) == 43;
            column.withVisible(mask, IntSet.of(4096));
            assert java.util.Arrays.equals(saved, partial);
            assert java.util.Arrays.equals(masked, column.masked);
        }
    }

    public static void main(String[] args) {
        reuseAfterGrowth();
        paletteBoundary(4, false);
        paletteBoundary(4, true);
        paletteBoundary(5, false);
        concurrentColumns();
        mixedPairs(false);
        mixedPairs(true);
        int protocol = Integer.getInteger("test.protocol");
        ByteBuffer data = ByteBuffer.allocate(8);
        ChunkLayout.skipCounters(data);
        assert data.position() == (protocol < 775 ? 2 : 4);
        var counters = new ByteArrayOutputStream();
        ChunkLayout.writeCounters(counters, 270);
        assert counters.size() == data.position();
        var count = ByteBuffer.wrap(counters.toByteArray());
        assert count.getShort() == 270;
        if (protocol >= 775) assert count.getShort() == 0;
        ChunkLayout.checkTail(ByteBuffer.allocate(0));
        reject(() -> ChunkLayout.checkTail(ByteBuffer.wrap(new byte[] {0, 1})));
        Runnable padding = () -> ChunkLayout.checkTail(ByteBuffer.allocate(2));
        if (protocol == 770) padding.run();
        else reject(padding);

        for (int words : new int[] {0, 1, 256, 512}) {
            var encoded = new ByteArrayOutputStream();
            ChunkLayout.writeLength(encoded, words);
            var in = ByteBuffer.wrap(encoded.toByteArray());
            if (protocol < 770) {
                assert Column.read(in) == words;
                in.rewind();
                reject(() -> ChunkLayout.checkLength(in, words + 1));
                in.rewind();
            } else assert encoded.size() == 0;
            ChunkLayout.checkLength(in, words);
            assert !in.hasRemaining();
        }
        repeatedPairs();
        System.out.println("PASS protocol " + protocol);
    }
}
