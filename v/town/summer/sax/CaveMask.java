package town.summer.sax;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.BitSet;

/** 地下空气用独立的分组索引。只认确定不透明的完整岩石，未知形状不能作遮挡证明。 */
final class CaveMask {
    private static final int AIR = id(Blocks.AIR);
    private static final int CAVE = id(Blocks.CAVE_AIR);
    private static final int STONE = id(Blocks.STONE);
    private static final int DEEP = id(Blocks.DEEPSLATE);
    private static final long[] NONE = new long[0];
    private static final boolean[] ROCK = new boolean[Block.BLOCK_STATE_REGISTRY.size()];

    static {
        for (Block block : new Block[] {Blocks.STONE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.GRANITE,
                Blocks.ANDESITE, Blocks.DIORITE, Blocks.BEDROCK, Blocks.COBBLESTONE, Blocks.COBBLED_DEEPSLATE,
                Blocks.OBSIDIAN, Blocks.DIRT, Blocks.CLAY, Blocks.GRAVEL, Blocks.CALCITE}) {
            for (var state : block.getStateDefinition().getPossibleStates()) ROCK[Block.getId(state)] = true;
        }
    }

    private static int id(Block block) {
        return Block.getId(block.defaultBlockState());
    }

    static boolean air(int id) {
        return id == AIR || id == CAVE;
    }

    static int filler(int y) {
        return y < 0 ? DEEP : STONE;
    }

    static boolean rock(int id) {
        return id >= 0 && id < ROCK.length && ROCK[id];
    }

    // 4³ 大组及组内小格都按 YZX 排列。八个 2³ 子组是同一个 long 的八个掩码。
    private static int group(int i) {
        return (i >>> 6 & 48) | (i >>> 4 & 12) | (i >>> 2 & 3);
    }

    private static int bit(int i) {
        return (i >>> 4 & 48) | (i >>> 2 & 12) | (i & 3);
    }

    private static int local(int group, int bit) {
        return (group & 48) << 6 | (group & 12) << 4 | (group & 3) << 2
                | (bit & 48) << 4 | (bit & 12) << 2 | (bit & 3);
    }

    static long[] groups(Column column, int section) {
        var slice = column.slices[section];
        long[] cached = slice.airGroups;
        if (cached != null) return cached;
        if (slice.ids != null) {
            boolean possible = false;
            for (int id : slice.ids) possible |= air(id);
            if (!possible) return slice.airGroups = NONE;
        }
        long[] result = new long[64];
        if (slice.width == 0) java.util.Arrays.fill(result, -1L);
        else for (int i = 0; i < 4096; i++) {
            if (air(slice.get(column.raw, i))) result[group(i)] |= 1L << bit(i);
        }
        return slice.airGroups = result;
    }

    static long[] edited(Tracked column, int section) {
        long[] groups = groups(column.shared.column, section);
        var edits = column.edits;
        if (edits == null || section >= edits.length || edits[section] == null) return groups;
        long[] result = java.util.Arrays.copyOf(groups, 64);
        for (var it = edits[section].int2IntEntrySet().fastIterator(); it.hasNext();) {
            var entry = it.next();
            int i = entry.getIntKey() & 4095;
            if (air(entry.getIntValue())) result[group(i)] |= 1L << bit(i);
            else result[group(i)] &= ~(1L << bit(i));
        }
        return result;
    }

    private final View view;
    private int x, y, z;
    // 两圈目标和一圈边缘最多横跨七列。按低位复用查到的列，命中还要核对完整坐标。
    private final Tracked[] nearby = new Tracked[64];
    long planes;

    CaveMask(View view) {
        this.view = view;
    }

    // 整个眼位格向外多留四格，给转弯、第三人称与两次位置回调之间的移动留余量。
    void begin(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    void end() {
        java.util.Arrays.fill(nearby, null);
    }

    // 光照与空气索引只随世界变化。在眼位变化时复用，绝不改写共享区块的位图。
    private static long[] darkAir(Tracked column, int n, CaveView.Layer layer) {
        long[] source = edited(column, n);
        if (layer.sky == null && layer.light == null) return source;
        long[] filtered = source;
        for (int g = 0; g < source.length; g++) {
            long cells = source[g];
            for (long bits = cells; bits != 0; bits &= bits - 1) {
                int j = Long.numberOfTrailingZeros(bits);
                int i = local(g, j);
                if ((layer.sky != null && layer.sky.get(i)) || (layer.light != null && layer.light.get(i)))
                    cells &= ~(1L << j);
            }
            if (cells == source[g]) continue;
            if (filtered == source) filtered = source.clone();
            filtered[g] = cells;
        }
        return filtered;
    }

    BitSet compute(Tracked column, int n, CaveView.Layer layer) {
        long[] groups = layer.darkAir;
        if (groups == null) layer.darkAir = groups = darkAir(column, n, layer);
        BitSet fill = null;
        int bx = column.blockX(0), by = column.blockY(n << 12), bz = column.blockZ(0);
        for (int g = 0; g < groups.length; g++) {
            long cells = groups[g];
            if (cells == 0) continue;
            int a = bx + (g & 3) * 4, b = by + (g >> 4) * 4, c = bz + (g & 12);
            if (!blocked(a, b, c, 4)) {
                long small = 0;
                for (int child = 0; child < 8; child++) {
                    int dx = (child & 1) * 2, dy = (child & 4) >> 1, dz = child & 2;
                    long part = cells & (0x00330033L << (dy * 16 + dz * 4 + dx));
                    if (part != 0 && blocked(a + dx, b + dy, c + dz, 2)) small |= part;
                }
                cells = small;
            }
            if (cells == 0) continue;
            if (fill == null) fill = new BitSet(4096);
            for (; cells != 0; cells &= cells - 1) fill.set(local(g, Long.numberOfTrailingZeros(cells)));
        }
        return fill;
    }

    private boolean blocked(int a, int b, int c, int width) {
        int dx = Math.abs(a + width / 2 - x);
        int dy = Math.abs(b + width / 2 - y);
        int dz = Math.abs(c + width / 2 - z);
        // 主轴先试。斜向移动会切换主轴，原来的岩壁仍可能完整挡住整组。
        int first = dx >= dy && dx >= dz ? 0 : dy >= dz ? 1 : 2;
        if (first == 0 && slice(0, x, y, z, a, b, c, width)) return true;
        if (first == 1 && slice(1, y, z, x, b, c, a, width)) return true;
        if (first == 2 && slice(2, z, x, y, c, a, b, width)) return true;
        return (first != 0 && slice(0, x, y, z, a, b, c, width))
                || (first != 1 && slice(1, y, z, x, b, c, a, width))
                || (first != 2 && slice(2, z, x, y, c, a, b, width));
    }

    // 主轴、另两轴循环排列。检查整束视线在一层岩壁上的外接矩形，不采样单条中心射线。
    private boolean slice(int axis, int eye, int u, int v, int target, int a, int b, int width) {
        int sign = target > eye ? 1 : -1;
        double nearest = sign > 0 ? target - eye - .5 : eye + .5 - target - width;
        if (nearest < 8) return false;
        double far = nearest + width;
        // 近处逐层检查，随后每四层一次。远处按指数拉开间距，保留原来的所有采样层。
        for (int offset = 0; offset < nearest - 5; offset = advance(offset)) {
            int plane = sign > 0 ? target - 1 - offset : target + width + offset;
            if (axis == 1 && ((plane - view.low) >>> 4) >= view.sectionCount) break;
            double d = nearest - .5 - offset;
            double lo = (d - 4.5) / (far - 4.5);
            double hi = (d + 4.5) / (nearest + 4.5);
            int startU = lower(u, a, lo, hi), endU = upper(u, a + width, lo, hi);
            int startV = lower(v, b, lo, hi), endV = upper(v, b + width, lo, hi);
            planes++;
            if (solid(axis, plane, startU, endU, startV, endV)) return true;
        }
        return false;
    }

    private static int advance(int offset) {
        if (offset < 3) return offset + 1;
        return offset < 31 ? offset + 4 : offset * 2 + 1;
    }

    private static int lower(int eye, int target, double lo, double hi) {
        int delta = target - (eye - 4);
        return eye - 4 + (int) Math.floor(delta * (delta < 0 ? hi : lo) - 1e-7);
    }

    private static int upper(int eye, int target, double lo, double hi) {
        int delta = target - (eye + 5);
        return eye + 5 + (int) Math.floor(delta * (delta > 0 ? hi : lo) + 1e-7);
    }

    // 把截面切在区块段边界上。竖墙按高度扫，水平截面按 Z 扫，每行最多 16 格。
    private boolean solid(int axis, int plane, int u, int endU, int v, int endV) {
        boolean alongZ = axis == 0;
        int start = axis == 2 ? u : v;
        int end = axis == 2 ? endU : endV;
        int row = axis == 2 ? v : u;
        int lastRow = axis == 2 ? endV : endU;
        for (int i = row; i <= lastRow; i = (i | 15) + 1) {
            int until = Math.min(lastRow, i | 15);
            for (int j = start; j <= end; j = (j | 15) + 1) {
                int bx = alongZ ? plane : j;
                int by = axis == 1 ? plane : i;
                int bz = alongZ ? j : axis == 1 ? i : plane;
                short[] rows = rows(bx >> 4, by >> 4, bz >> 4);
                if (rows == null) return false;
                if (!contains(rows, axis, plane & 15, i & 15, until & 15,
                        j & 15, Math.min(end, j | 15) & 15)) return false;
            }
        }
        return true;
    }

    private static boolean contains(short[] rows, int axis, int plane, int from, int to, int lo, int hi) {
        int required = (2 << hi) - (1 << lo);
        int stride = axis == 1 ? 1 : 16;
        int base = axis == 1 ? plane << 4 : axis == 0 ? 256 + plane : plane;
        for (int p = base + from * stride, last = base + to * stride; p <= last; p += stride)
            if ((rows[p] & required) != required) return false;
        return true;
    }

    // 同一轮只有 Netty 线程处理本连接的增量与卸载。结束时不能持有上一轮的列。
    private short[] rows(int chunkX, int sectionY, int chunkZ) {
        int slot = (chunkZ & 7) << 3 | (chunkX & 7);
        Tracked col = nearby[slot];
        if (col == null || col.worldKey.x() != chunkX || col.worldKey.z() != chunkZ) {
            col = view.columns.get(View.key(chunkX, chunkZ));
            if (col == null) return null;
            nearby[slot] = col;
        }
        int n = sectionY - (col.shared.column.minimum >> 4);
        if (n < 0 || n >= col.shared.column.slices.length) return null;
        var edits = col.edits;
        if (edits == null || n >= edits.length || edits[n] == null)
            return rockRows(col.shared.column, n);
        if (col.caveWalls == null) col.caveWalls = new short[col.shared.column.slices.length][];
        if (col.caveWalls[n] != null) return col.caveWalls[n];
        short[] rows = rockRows(col.shared.column, n).clone();
        for (var it = edits[n].int2IntEntrySet().fastIterator(); it.hasNext();) {
            var entry = it.next();
            put(rows, entry.getIntKey() & 4095, rock(entry.getIntValue()));
        }
        return col.caveWalls[n] = rows;
    }

    // 同一方块分别在沿 X 和沿 Z 的行里占一位，供全部玩家共享。
    private static void put(short[] rows, int i, boolean rock) {
        int x = i & 15, z = i >> 4 & 15;
        int a = i >> 4, b = 256 + ((i >> 4) & 240) + x;
        if (rock) {
            rows[a] |= 1 << x;
            rows[b] |= 1 << z;
        } else {
            rows[a] &= ~(1 << x);
            rows[b] &= ~(1 << z);
        }
    }

    private static short[] rockRows(Column column, int section) {
        var slice = column.slices[section];
        var cached = slice.rockRows;
        if (cached != null) return cached;
        short[] rows = new short[512];
        if (slice.width == 0) {
            if (rock(slice.ids[0])) java.util.Arrays.fill(rows, (short) -1);
        } else for (int i = 0; i < 4096; i++) {
            if (rock(slice.get(column.raw, i))) put(rows, i, true);
        }
        return slice.rockRows = rows;
    }
}
