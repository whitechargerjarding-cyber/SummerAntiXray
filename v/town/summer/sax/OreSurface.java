package town.summer.sax;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

import java.util.Arrays;

/**
 * 按高度排序的候选矿位。每个位置的六位标志只描述本列内可以看向的面。
 * 列外邻居取决于玩家实际收到的区块，因此只在连接自己的视图中过滤。
 */
final class OreSurface {
    final int[] positions;
    final byte[] faces;
    private volatile int[] bounds;

    private OreSurface(int[] positions, byte[] faces) {
        this.positions = positions;
        this.faces = faces;
    }

    // 近处和刚被修改的候选往往无需整段剔除。共享结果一经发布就不再修改。
    int bounds(int section) {
        var current = bounds;
        if (current == null) bounds = current = SectionOcclusion.bounds(positions);
        return current[section];
    }

    static final OreSurface EMPTY = new OreSurface(Column.EMPTY, new byte[0]);
    static final int WEST = 1, EAST = 2, DOWN = 4, UP = 8, NORTH = 16, SOUTH = 32;
    static final int ALL_SIDES = WEST | EAST | NORTH | SOUTH;
    private static final int LAYER = 256;
    private static final byte[] SIDES = new byte[LAYER];

    static {
        for (int i = 0; i < 16; i++) {
            SIDES[i << 4] |= WEST;
            SIDES[(i << 4) + 15] |= EAST;
            SIDES[i] |= NORTH;
            SIDES[240 + i] |= SOUTH;
        }
    }

    static int sides(int index) {
        return SIDES[index & 255];
    }

    private static final ThreadLocal<Buffer> LOCAL = ThreadLocal.withInitial(() -> new Buffer(256));

    static OreSurface shared(Column column, Object[] shapes) {
        if (column.ores.length == 0) return EMPTY;
        Buffer result = buffer(column.ores.length);
        for (int i : column.ores) {
            int bits = openFaces(column, shapes, null, i);
            if (bits != 0) result.add(i, bits);
        }
        return result.freeze();
    }

    private static int openFaces(Column c, Object[] shapes, Int2IntOpenHashMap[] edits, int i) {
        int bits = 0;
        if ((i & 15) == 0 || shapes[c.state(i - 1, edits)] != null) bits |= WEST;
        if ((i & 15) == 15 || shapes[c.state(i + 1, edits)] != null) bits |= EAST;
        if (i < LAYER || shapes[c.state(i - LAYER, edits)] != null) bits |= DOWN;
        if (i >= (c.slices.length << 12) - LAYER || shapes[c.state(i + LAYER, edits)] != null)
            bits |= UP;
        if ((i & 240) == 0 || shapes[c.state(i - 16, edits)] != null) bits |= NORTH;
        if ((i & 240) == 240 || shapes[c.state(i + 16, edits)] != null) bits |= SOUTH;
        return bits;
    }

    private static boolean exposed(Tracked view, Sight sight, int i, int bits) {
        if (bits == 0) return false;
        int edges = sides(i);
        Column base = view.shared.column;
        if (i < LAYER) edges |= DOWN;
        if (i >= (base.slices.length << 12) - LAYER) edges |= UP;
        if ((bits & ~edges) != 0) return true;
        int x = view.blockX(i), y = view.blockY(i), z = view.blockZ(i);
        // 到达、遗忘或编辑相邻列都会使这里的结果失效。世界上下界没有邻居。
        return ((edges & WEST) != 0 && !sight.opaque(x - 1, y, z))
                || ((edges & EAST) != 0 && !sight.opaque(x + 1, y, z))
                || ((edges & NORTH) != 0 && !sight.opaque(x, y, z - 1))
                || ((edges & SOUTH) != 0 && !sight.opaque(x, y, z + 1));
    }

    OreSurface filterBorders(Tracked view, Sight sight, OreSurface previous, int changed) {
        if (changed >= 0) {
            // 邻列没变，范围以外已经做过的跨列判断仍然有效。
            int from = Math.max(0, changed - LAYER);
            int until = changed + LAYER + 1;
            int first = lowerBound(positions, from), end = lowerBound(positions, until);
            int prefix = lowerBound(previous.positions, from);
            int suffix = lowerBound(previous.positions, until);
            if (first == end && prefix == suffix) return previous;
            Buffer next = buffer(prefix + end - first + previous.positions.length - suffix);
            next.copy(previous, 0, prefix);
            for (int n = first; n < end; n++) {
                if (exposed(view, sight, positions[n], faces[n])) next.add(positions[n], faces[n]);
            }
            next.copy(previous, suffix, previous.positions.length);
            return next.matches(previous) ? previous : next.freeze();
        }

        Buffer kept = null;
        for (int n = 0; n < positions.length; n++) {
            if (!exposed(view, sight, positions[n], faces[n])) {
                if (kept == null) {
                    kept = buffer(positions.length);
                    kept.copy(this, 0, n);
                }
            } else if (kept != null) kept.add(positions[n], faces[n]);
        }
        if (kept == null) return this;
        return kept.matches(previous) ? previous : kept.freeze();
    }

    // 局部修改只可能改变自己及六个邻居。索引中上下相邻格恰好相差 256。
    // 同批多次修改或版本跳变时，完整合并两份有序索引，避免依赖过期前缀。
    OreSurface refresh(Tracked view, SummerAntiXray plugin, int changed) {
        Column base = view.shared.column;
        var edits = view.edits;
        if (edits == null) return base.surface(plugin.shapes);
        int from = changed < 0 ? 0 : Math.max(0, changed - LAYER);
        int until = changed < 0 ? Integer.MAX_VALUE : changed + LAYER + 1;
        int[] original = base.ores, added = view.additions;
        int a = lowerBound(original, from), b = lowerBound(added, from);
        int endA = lowerBound(original, until), endB = lowerBound(added, until);
        int prefix = lowerBound(positions, from), suffix = lowerBound(positions, until);
        if (a == endA && b == endB && prefix == suffix) return this;

        Buffer next = buffer(prefix + (endA - a) + (endB - b) + positions.length - suffix);
        next.copy(this, 0, prefix);
        while (a < endA || b < endB) {
            int i = b == endB || (a < endA && original[a] < added[b]) ? original[a++] : added[b++];
            if (plugin.mask[base.state(i, edits)] == 0) continue;
            int bits = openFaces(base, plugin.shapes, edits, i);
            if (bits != 0) next.add(i, bits);
        }
        if (next.size == suffix
                && Arrays.equals(positions, prefix, suffix, next.positions, prefix, suffix)
                && Arrays.equals(faces, prefix, suffix, next.faces, prefix, suffix)) return this;
        next.copy(this, suffix, positions.length);
        return next.freeze();
    }

    private static int lowerBound(int[] values, int key) {
        if (key <= 0 || values.length == 0) return 0;
        if (key > values[values.length - 1]) return values.length;
        int index = Arrays.binarySearch(values, key);
        return index < 0 ? ~index : index;
    }

    // 只复用临时空间。极端建筑的超大索引不会常驻线程或泄漏给其他连接。
    private static Buffer buffer(int capacity) {
        Buffer b = LOCAL.get();
        if (capacity > b.positions.length) return new Buffer(capacity);
        b.size = 0;
        return b;
    }

    private static final class Buffer {
        final int[] positions;
        final byte[] faces;
        int size;

        Buffer(int capacity) {
            positions = new int[capacity];
            faces = new byte[capacity];
        }

        void add(int index, int bits) {
            positions[size] = index;
            faces[size++] = (byte) bits;
        }

        void copy(OreSurface source, int from, int until) {
            int count = until - from;
            if (count == 0) return;
            System.arraycopy(source.positions, from, positions, size, count);
            System.arraycopy(source.faces, from, faces, size, count);
            size += count;
        }

        boolean matches(OreSurface surface) {
            return size == surface.positions.length
                    && Arrays.equals(positions, 0, size, surface.positions, 0, size)
                    && Arrays.equals(faces, 0, size, surface.faces, 0, size);
        }

        OreSurface freeze() {
            if (size == 0) return EMPTY;
            return new OreSurface(Arrays.copyOf(positions, size), Arrays.copyOf(faces, size));
        }
    }
}
