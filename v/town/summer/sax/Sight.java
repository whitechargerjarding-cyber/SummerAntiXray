package town.summer.sax;

import static town.summer.sax.SummerAntiXray.PASS;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.longs.LongArrayList;

import net.minecraft.world.phys.AABB;

/**
 * Thread-confined ray traversal. The scheduler tracks reads, packet and diagnostic probes never do.
 */
public final class Sight {
    private final View view;
    private final SummerAntiXray plugin;
    private final boolean track;
    private LongArrayList reviewGaps;

    Sight(View view, boolean track) {
        this.view = view;
        this.track = track;
        this.plugin = view.plugin;
    }

    public double ox, oy, oz;

    void begin(View.Eye e) {
        rule = plugin.rules.current();
        ox = e.x();
        oy = e.y();
        oz = e.z();
        blocker = previousBlocker = eyeClear = missing = false;
    }

    // Four-by-four direct cache scoped to one scheduler grant. A tag is mandatory
    // because the same slot can refer to distant columns during a sweep.
    final Tracked[] recent = new Tracked[16];
    private final long[] tags = new long[16];
    Tracked cached;
    private long cachedKey;
    boolean eyeClear;
    int reads, rayCount, reusedBoxes;
    public int rejected;

    int get(int x, int y, int z) {
        reads++;
        long k = key(x >> 4, z >> 4);
        Tracked c = cached;
        if (c == null || cachedKey != k) {
            int slot = ((x >> 4) & 3) | ((z >> 2) & 12);
            c = recent[slot];
            if (c == null || tags[slot] != k) {
                c = view.columns.get(k);
                recent[slot] = c;
                tags[slot] = k;
            }
            cachedKey = k;
            cached = c;
        }
        if (c == null) {
            if (track) view.invalidateNegative();
            else missing = true;
            if (reviewGaps != null && !reviewGaps.contains(k)) reviewGaps.add(k);
            return -1;
        }
        int index = c.index(x, y, z);
        long bit = 1L << (index >>> 12);
        if (track && (c.traversed & bit) == 0) c.traversed |= bit;
        return c.get(index);
    }

    public boolean opaque(int x, int y, int z) {
        int id = get(x, y, z);
        return id < 0 || plugin.shapes[id] == null;
    }

    // 仅在复核已公开矿位时收集实际缺失的列。普通扫描和诊断不保留经过的路径。
    boolean obstructed(int x, int y, int z, LongArrayList gaps) {
        reviewGaps = gaps;
        try {
            return sealed(x, y, z) || !visible(x, y, z);
        } finally {
            reviewGaps = null;
        }
    }

    boolean sealed(int x, int y, int z) {
        return opaque(x + 1, y, z)
                && opaque(x - 1, y, z)
                && opaque(x, y + 1, z)
                && opaque(x, y - 1, z)
                && opaque(x, y, z + 1)
                && opaque(x, y, z - 1);
    }

    // A full cube which stopped the preceding ray can shadow a neighboring ore.
    // Reuse it only within the same immutable-eye grant. At parameter t the whole
    // target cube has side t. Strict containment proves all sample rays blocked.
    public boolean shadow, blocker, centerHit;
    public double bx, by, bz, px, py, pz;
    public boolean previousBlocker;
    boolean diagnostic, missing;
    String firstBlock;
    private Rule rule;

    public interface Rule {
        boolean visible(Sight sight, int x, int y, int z);

        boolean buried(Sight sight, int x, int y, int z);
    }

    boolean visible(int x, int y, int z) {
        if (track && reviewGaps == null && builtIn() && pathBlocked(x, y, z)) {
            rejected++;
            return false;
        }
        return evaluate(x, y, z, false);
    }

    // 眼位到整块矿石的线段在比例 t 处落入边长 t 的立方体。
    // 中点未挡住时再查靠近矿石的岩壁。任一截面全部实心即可否决，边界向外取整。
    private boolean pathBlocked(int x, int y, int z) {
        double dx = x + .5 - ox, dy = y + .5 - oy, dz = z + .5 - oz;
        // 近处直接走原射线，同时保证两个截面都不碰目标格。
        if (dx * dx + dy * dy + dz * dz < 12 * 12) return false;
        return solidBox(ox + dx * .5, oy + dy * .5, oz + dz * .5, .2500001)
                || solidBox(ox + dx * .75, oy + dy * .75, oz + dz * .75, .3750001);
    }

    Rule rule() {
        return rule;
    }

    boolean builtIn() {
        return rule instanceof RayKernel;
    }

    boolean buried(int x, int y, int z) {
        return evaluate(x, y, z, true);
    }

    private boolean evaluate(int x, int y, int z, boolean section) {
        try {
            return section ? rule.buried(this, x, y, z) : rule.visible(this, x, y, z);
        } catch (RuntimeException | LinkageError e) {
            if (rule instanceof RayKernel) throw e;
            plugin.rules.failed(rule);
            return false;
        }
    }

    private static double delta(double s, double d, int b) {
        return d == 0 ? Double.POSITIVE_INFINITY : ((d < 0 ? b : b + 1) - s) / d;
    }

    private boolean otherBlock(int x, int y, int z, double a, double b, double c) {
        return Math.abs(x + .5 - ox - a) > .5
                || Math.abs(y + .5 - oy - b) > .5
                || Math.abs(z + .5 - oz - c) > .5;
    }

    // Segment vs shrunken unit box, via the three slab axes and three
    // segment cross axes. A cached full block can only veto, never disclose.
    private static boolean crosses(double x, double y, double z, double a, double b, double c) {
        double ax = Math.abs(x), ay = Math.abs(y), az = Math.abs(z);
        return Math.abs(2 * a - x) < ax + .999999
                && Math.abs(2 * b - y) < ay + .999999
                && Math.abs(2 * c - z) < az + .999999
                && Math.abs(a * y - b * x) <= .499999 * (ax + ay)
                && Math.abs(a * z - c * x) <= .499999 * (ax + az)
                && Math.abs(b * z - c * y) <= .499999 * (ay + az);
    }

    public boolean ray(int tx, int ty, int tz, double x, double y, double z, boolean center) {
        double dx = x - ox, dy = y - oy, dz = z - oz;
        // 相邻射线可能交替撞上两道墙。换目标后，任意一道墙也可能是目标本身。
        if ((blocker && otherBlock(tx, ty, tz, bx, by, bz) && crosses(dx, dy, dz, bx, by, bz))
                || (previousBlocker && otherBlock(tx, ty, tz, px, py, pz)
                        && crosses(dx, dy, dz, px, py, pz))) {
            rejected++;
            return false;
        }
        rayCount++;
        int a = (int) Math.floor(ox), b = (int) Math.floor(oy), c = (int) Math.floor(oz);
        double nx = delta(ox, dx, a), ny = delta(oy, dy, b), nz = delta(oz, dz, c);
        double ix = Math.abs(1 / dx), iy = Math.abs(1 / dy), iz = Math.abs(1 / dz);
        // Reuse a directly indexed slice only until the ray leaves it.
        // Edited sections stay on the overlay path. A concurrent edit fences publication.
        Column.Section slice = null;
        byte[] raw = null;
        int sx = 0, sy = 0, sz = 0;
        boolean empty = false;
        double entry = 0;
        for (int n = 0; n < 1024; n++) {
            if (a == tx && b == ty && c == tz) return true;
            // Reuse the eye cell only within this grant. Publication still validates camera and
            // revision.
            if (n != 0 || !eyeClear) {
                AABB[] boxes;
                if (slice != null && ((a ^ sx) | (b ^ sy) | (c ^ sz)) >>> 4 == 0) {
                    if (empty) boxes = PASS;
                    else {
                        reads++;
                        boxes =
                                plugin.shapes[
                                        slice.get(
                                                raw, ((b & 15) << 8) | ((c & 15) << 4) | (a & 15))];
                    }
                } else {
                    int id = get(a, b, c);
                    if (id < 0) return false;
                    boxes = plugin.shapes[id];
                    slice = null;
                    Column col = cached.shared.column;
                    int height = (b - col.minimum) >>> 4;
                    var edits = cached.edits;
                    if (edits == null || height >= edits.length || edits[height] == null) {
                        sx = a;
                        sy = b;
                        sz = c;
                        slice = col.slices[height];
                        raw = col.raw;
                        empty = slice.width == 0 && boxes == PASS;
                    }
                }
                if (boxes == null) {
                    if (diagnostic && firstBlock == null) firstBlock = a + "," + b + "," + c + "（整格）";
                    if (blocker && (bx != a + .5 - ox || by != b + .5 - oy || bz != c + .5 - oz)) {
                        px = bx;
                        py = by;
                        pz = bz;
                        previousBlocker = true;
                    }
                    blocker = true;
                    bx = a + .5 - ox;
                    by = b + .5 - oy;
                    bz = c + .5 - oz;
                    if (center) {
                        // At the same interpolation time, rays to every point of
                        // the ore are inside a cube of side t. Require strict containment.
                        double t = (entry + Math.min(1, Math.min(nx, Math.min(ny, nz)))) * .5;

                        centerHit = true;
                        double margin = .5 * (1 - t) - 1e-7;
                        shadow =
                                margin > 0
                                        && Math.abs(ox - a + dx * t - .5) < margin
                                        && Math.abs(oy - b + dy * t - .5) < margin
                                        && Math.abs(oz - c + dz * t - .5) < margin;
                    }
                    return false;
                }
                if (n == 0 && boxes.length == 0) eyeClear = true;
                for (AABB box : boxes)
                    if (intersects(box, ox - a, oy - b, oz - c, dx, dy, dz)) {
                        if (diagnostic && firstBlock == null) firstBlock = a + "," + b + "," + c + "（局部形状）";
                        return false;
                    }
            }
            // Ties touch a voxel edge. Refuse the ambiguous ray; other samples may pass.
            double t = Math.min(nx, Math.min(ny, nz));
            if (t > 1 || (nx == t ? 1 : 0) + (ny == t ? 1 : 0) + (nz == t ? 1 : 0) > 1)
                return false;
            entry = t;
            if (nx == t) {
                a += dx < 0 ? -1 : 1;
                nx += ix;
            } else if (ny == t) {
                b += dy < 0 ? -1 : 1;
                ny += iy;
            } else {
                c += dz < 0 ? -1 : 1;
                nz += iz;
            }
        }
        return false;
    }

    static boolean intersects(
            AABB box, double x, double y, double z, double dx, double dy, double dz) {
        double lo = 0, hi = 1;
        for (int i = 0; i < 3; i++) {
            double l = i == 0 ? box.minX : i == 1 ? box.minY : box.minZ;
            double h = i == 0 ? box.maxX : i == 1 ? box.maxY : box.maxZ;
            double s = i == 0 ? x : i == 1 ? y : z, d = i == 0 ? dx : i == 1 ? dy : dz;
            if (d == 0) {
                if (s < l || s > h) return false;
                continue;
            }
            double a = (l - s) / d, b = (h - s) / d;
            lo = Math.max(lo, Math.min(a, b));
            hi = Math.min(hi, Math.max(a, b));
            if (lo > hi) return false;
        }
        return true;
    }

    public boolean solidBox(double x, double y, double z, double half) {
        return solidBox((int) Math.floor(x - half), (int) Math.floor(y - half), (int) Math.floor(z - half),
                (int) Math.floor(x + half), (int) Math.floor(y + half), (int) Math.floor(z + half));
    }

    boolean solidBox(int x0, int y0, int z0, int x1, int y1, int z1) {
        for (int b = y0; b <= y1; b++)
            for (int d = z0; d <= z1; d++)
                for (int a = x0; a <= x1; a++) {
                    int id = get(a, b, d);
                    if (id < 0 || plugin.shapes[id] != null) return false;
                }
        return true;
    }
}
