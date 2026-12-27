package town.summer.sax;

import static town.summer.sax.ProjectionStats.*;

import io.netty.channel.*;

import it.unimi.dsi.fastutil.ints.*;

import net.minecraft.core.*;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.level.block.Block;

import town.summer.sax.Publication.Hit;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一个连接对应一份视图。Netty 写入投影和地形，实体调度器维护眼位与遍历进度。
 * 计算结果回到 Netty 后仍要核对版本和眼位，失效时只能重新计算。
 */
final class View extends ChannelOutboundHandlerAdapter {
    private static final int NEAR_RADIUS = 12;
    private static final int NEAR_LIMIT = 96;
    private static final int SWEEP_LIMIT = 768;

    static long key(int x, int z) {
        // Long.hashCode 直接异或高低位，原始坐标会让整条对角线挤进同一桶。
        return (long) x << 32 | ((z ^ (x * 0x9e3779b9)) & 0xffffffffL);
    }

    private static int columnZ(long key) {
        return (int) key ^ ((int) (key >> 32) * 0x9e3779b9);
    }

    final SummerAntiXray plugin;
    volatile ChannelHandlerContext ctx;
    volatile boolean closed;
    volatile Object ticker;

    // Netty 安装地形和单格编辑。active 只包含当前客户端仍有公开矿位的列。
    final ConcurrentHashMap<Long, Tracked> columns = new ConcurrentHashMap<>();
    final Set<Tracked> active = ConcurrentHashMap.newKeySet();
    volatile int[] mask;
    volatile String dimension;
    volatile boolean protecting;
    int low, sectionCount;
    BlockWatch watch;
    volatile long revision, geometry, arrivals;
    volatile long changedAt = Long.MIN_VALUE, changedCell;

    // 调度器发布当前眼位，Netty 发布开口提示。版本核对失败时丢弃待发结果。
    record Eye(double x, double y, double z) {}
    volatile Eye latest;
    volatile long eyeColumn = Long.MIN_VALUE;
    private volatile long camera;
    volatile int pending;
    private final AtomicLong urgent = new AtomicLong(Long.MIN_VALUE);
    private final OpeningSearch search = new OpeningSearch();
    private final VisibilityReview review = new VisibilityReview(this);

    // 以下游标只在玩家调度器推进。整块重发使用独立的 Sight。
    final Sight sight;
    private final ArrayList<Hit> allow = new ArrayList<>();
    double ox, oy, oz;
    long gap = Long.MIN_VALUE;
    private long last = -1, received;
    private long passId, eyeSerial, priorityEye = -1;
    private int nextNearby = -1, nextIndex;
    private boolean incremental;
    private double hx, hy, hz;

    private Iterator<Tracked> sweep, skyline;
    private Tracked sweepColumn;
    private int[] indices = Column.EMPTY;
    private int cursor;
    private long scanEye = -1, scanBorder;
    private boolean again, yieldedSweep, refreshSkyline;

    // 时间片结束后一次汇总，避免每个矿位都写共享计数。
    private Budget.Slice previous;
    private long queued;
    private int missed;
    private int faceCount, reused, visited, enclosed, grouped, outside;

    View(SummerAntiXray p) {
        plugin = p;
        mask = p.mask;
        dimension = "";
        sight = new Sight(this, true);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext c) {
        ctx = c;
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext c) {
        closed = true;
        clear();
    }

    // 同一批次内拆掉又放回同种矿石时，最终状态 ID 可能完全没有变化。
    void placed(String world, int x, int y, int z, int id) {
        if (!protecting || !world.equals(dimension)) return;
        long position = key(x >> 4, z >> 4);
        Tracked column = columns.get(position);
        if (column == null || column.disclosed.isEmpty()) return;
        int index = column.index(x, y, z);
        var context = ctx;
        if (!column.disclosed.contains(index) || context == null) return;
        context.executor().execute(() -> {
            if (closed || columns.get(position) != column || !column.disclosed.contains(index)
                    || !plugin.ores.same(column.get(index), id)) return;
            revoke(column, index);
            prioritize(position);
            revision++;
            var block = new BlockPos(x, y, z);
            if (watch != null) watch.block(block, id, mask[id], "重新放置");
            context.writeAndFlush(new ClientboundBlockUpdatePacket(block, Block.stateById(mask[id])));
        });
    }

    void close() {
        closed = true;
        var context = ctx;
        if (context == null) return;
        context.executor().execute(() -> {
            clear();
            if (context.pipeline().context(this) != null) context.pipeline().remove(this);
        });
    }

    void clear() {
        watch = null;
        search.discardHints();
        columns.values().forEach(t -> plugin.release(t.worldKey, t.shared));
        columns.clear();
        active.clear();
        latest = null;
        invalidateSight(Long.MIN_VALUE);
        revision++;
    }

    private void invalidate(int x, int z) {
        Tracked col = columns.get(key(x, z));
        if (col != null) col.border++;
    }

    void adjacent(int x, int z) {
        adjacent(x, z, OreSurface.ALL_SIDES);
    }

    void adjacent(int x, int z, int sides) {
        if ((sides & OreSurface.WEST) != 0) invalidate(x - 1, z);
        if ((sides & OreSurface.EAST) != 0) invalidate(x + 1, z);
        if ((sides & OreSurface.NORTH) != 0) invalidate(x, z - 1);
        if ((sides & OreSurface.SOUTH) != 0) invalidate(x, z + 1);
    }

    void forget(int x, int z) {
        if (watch != null) watch.unload(x, z);
        Tracked t = columns.remove(key(x, z));
        if (t != null) {
            active.remove(t);
            adjacent(x, z);
            plugin.release(t.worldKey, t.shared);
            invalidateSight(Long.MIN_VALUE);
            revision++;
        }
    }

    @Override
    public void write(ChannelHandlerContext c, Object msg, ChannelPromise promise) {
        try {
            if (watch != null && watch.expired()) watch = null;
            c.write(Projection.map(this, msg), promise);
        } catch (Throwable e) {
            errors.increment();
            promise.tryFailure(e);
            plugin.owner.getLogger()
                    .log(java.util.logging.Level.SEVERE, "SAX projection failed，已断开异常连接", e);
            c.close();
        }
    }

    void revoke(Tracked t, int index) {
        if (!t.disclosed.contains(index)) return;
        t.revoke(index);
        if (t.disclosed.isEmpty()) active.remove(t);
    }

    void replace(Tracked t, IntSet copy) {
        boolean wasEmpty = t.disclosed.isEmpty();
        t.disclosed = copy.isEmpty() ? IntSets.EMPTY_SET : copy;
        if (wasEmpty != copy.isEmpty()) {
            if (wasEmpty) active.add(t);
            else active.remove(t);
        }
    }

    void invalidateSight(long cell) {
        review.invalidate(cell);
    }

    static int distance(long a, long b) {
        if (a == Long.MIN_VALUE || b == Long.MIN_VALUE) return Integer.MAX_VALUE;
        return Math.max(Math.abs((int) (a >> 32) - (int) (b >> 32)), Math.abs(columnZ(a) - columnZ(b)));
    }

    void prioritize(long k) {
        long eye = eyeColumn, prev = urgent.get();
        if (prev == Long.MIN_VALUE || distance(k, eye) <= distance(prev, eye)) urgent.set(k);
        else urgent.compareAndSet(Long.MIN_VALUE, k);
    }

    void opening(BlockPos p) {
        search.offer(p, latest);
    }

    private int[] exposed(Tracked column) {
        column.refreshExposure(plugin, sight);
        return column.exposed;
    }

    // 若改动影响了某格通视，眼位到目标中心的线段必在各轴上经过改动中心 ±1。
    // 该范围包含目标和改动自身的两个半格，也包含相邻格的露出面变化。
    boolean affected(int x, int y, int z, double hx, double hy, double hz) {
        return intersects(x + .5 - ox, y + .5 - oy, z + .5 - oz, hx, hy, hz, 1.000001);
    }

    // 线段与扩大的改动方块必须在三个坐标轴和三个叉积轴上都重叠。
    // 只用于排除不相关的目标，命中后仍须逐格验证视线。
    static boolean intersects(double x, double y, double z, double hx, double hy, double hz,
            double radius) {
        if (hx > Math.max(0, x) + radius || hx < Math.min(0, x) - radius
                || hy > Math.max(0, y) + radius || hy < Math.min(0, y) - radius
                || hz > Math.max(0, z) + radius || hz < Math.min(0, z) - radius) return false;
        return Math.abs(x * hy - y * hx) <= radius * (Math.abs(x) + Math.abs(y))
                && Math.abs(x * hz - z * hx) <= radius * (Math.abs(x) + Math.abs(z))
                && Math.abs(y * hz - z * hy) <= radius * (Math.abs(y) + Math.abs(z));
    }

    private boolean skipSection(Tracked column, int section) {
        int x = column.worldKey.x() << 4;
        int y = column.shared.column.minimum + (section << 4);
        int z = column.worldKey.z() << 4;
        // 每个矿位中心离段中心最多 7.5 格，沿线插值只会缩小这个偏移。
        if (incremental && !intersects(x + 8 - ox, y + 8 - oy, z + 8 - oz,
                hx, hy, hz, 8.500001)) return true;
        return sight.buried(x, y, z);
    }

    void tick(double x, double y, double z, String dim) {
        if (closed || !protecting || !dim.equals(dimension)) return;
        long r = revision, stamp = geometry;
        boolean moved = ox != x || oy != y || oz != z;
        if (moved || latest == null) latest = new Eye(x, y, z);
        review.schedule(moved, x, y, z);
        long fresh = arrivals;
        boolean added = received != fresh;
        boolean reviewOnly = !moved && r == last && !added && pending == 0 && !search.pending();
        if (reviewOnly && !review.pending()) return;
        prepareSweep(moved, r, fresh, x, y, z);
        long start = System.nanoTime();
        if (queued == 0) queued = start;
        boolean jump =
                moved
                        && last != -1
                        && (Math.abs(x - ox) > 5 || Math.abs(z - oz) > 5 || Math.abs(y - oy) > 5);
        if (moved) eyeSerial++;
        if (moved || r != last) {
            ox = x;
            oy = y;
            oz = z;
            last = r;
            camera++;
            again = true;
            eyeColumn = key((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
        }
        if (!reviewOnly) pending = 1;
        // 传送后等地形更新，避免用起点的墙体判断终点的矿物。
        if (jump) {
            review.prioritize(Long.MIN_VALUE);
            discardSweep();
            return;
        }
        var slice = plugin.budget.now(previous);
        previous = slice;
        boolean local = distance(urgent.get(), eyeColumn) <= 1;
        long allowance = slice.allowance(missed, local);
        if (allowance == 0) {
            missed++;
            return;
        }
        missed = 0;
        maxWait.accumulate(start - queued);
        var snapshot = latest;
        try {
            if (snapshot == null) return;
            sight.begin(snapshot);
            // 所有射线都从眼位格出发。眼位格本身可能是目标矿物，不能一并排除。
            int ex = (int) Math.floor(x), ey = (int) Math.floor(y), ez = (int) Math.floor(z);
            int eye = sight.get(ex, ey, ez);
            sight.eyeClear =
                    eye >= 0 && plugin.shapes[eye] != null && plugin.shapes[eye].length == 0;
            boolean solid = eye >= 0 && plugin.shapes[eye] == null && mask[eye] == 0;
            if (review.pending()) review.resume(start, allowance, solid);
            if (reviewOnly) {
                pending = 0;
                return;
            }
            if (solid) {
                discardSweep();
                refreshSkyline = false;
                again = false;
                pending = 0;
                return;
            }
            findVisible(start, allowance, local);
        } finally {
            enqueue(r, stamp, snapshot);
            long ns = System.nanoTime() - start;
            finishGrant(ns);
            slice.charge(ns);
            if (sweep == null && !review.pending()) queued = 0;
        }
    }

    private void prepareSweep(boolean moved, long r, long fresh, double x, double y, double z) {
        boolean added = received != fresh;
        if (moved || added || r != last) {
            nextNearby = -1;
            if (added
                    || r != last
                    || Math.floor(y) != Math.floor(oy)
                    || Math.floor(x) != Math.floor(ox)
                    || Math.floor(z) != Math.floor(oz)) refreshSkyline = true;
            long cell = changedCell;
            incremental =
                    !moved
                            && !added
                            && pending == 0
                            && sweep == null
                            && last >= 0
                            && r == last + 1
                            && changedAt == r
                            && revision == r;
            if (incremental) {
                hx = BlockPos.getX(cell) + .5 - ox;
                hy = BlockPos.getY(cell) + .5 - oy;
                hz = BlockPos.getZ(cell) + .5 - oz;
            }
        }
        if (added) {
            received = fresh;
            again = true;
        }
    }

    private void discardSweep() {
        skyline = null;
        search.clear();
        search.discardHints();
        sweep = null;
        sweepColumn = null;
        indices = Column.EMPTY;
    }

    private void findVisible(long start, long allowance, boolean local) {
        if (sweep == null) {
            sweep = columns.values().iterator();
            again = false;
        }
        // 近处命中可以提前交付，连续移动时仍给普通遍历留出执行机会。
        long focus = urgent.getAndSet(Long.MIN_VALUE);
        // 去重只在本时间片有效。邻列到达后，候选列表和路径都可能变化。
        passId++;
        boolean freshOpening = search.take(this, local && !yieldedSweep, start, allowance);
        // 预算耗尽时保留上次开口的搜索进度，新开口可以取代它。
        boolean aiming =
                search.pending()
                        && allow.isEmpty()
                        && (!freshOpening || !yieldedSweep);
        if (aiming && search.resume(this, start, allowance)) search.clear();
        if (!allow.isEmpty()) review.prioritize(allow.getFirst().pos().asLong());
        // 开口搜索未完成时，不再遍历九列近邻。
        if (!search.pending()
                && allow.isEmpty()
                && (nextNearby >= 0
                        || yieldedSweep
                        || distance(focus, eyeColumn) <= 1
                        || priorityEye != eyeSerial)) {
            priorityEye = eyeSerial;
            nearby(start, allowance, local && !yieldedSweep);
        }
        // 普通遍历最多让出一次时间片。即使连续开墙，远处矿物也有机会恢复。
        yieldedSweep =
                !yieldedSweep
                        && (local && !allow.isEmpty()
                                || aiming && System.nanoTime() - start >= allowance);
        if (!yieldedSweep) {
            if ((refreshSkyline || skyline != null)
                    && System.nanoTime() - start < allowance / 3)
                scanSkyline(start, allowance / 3);
            resumeSweep(start, allowance);
            if (sweep == null) skyline = null;
        }
    }

    private void enqueue(long rev, long stamp, Eye snapshot) {
        review.appendTo(allow);
        if (allow.isEmpty()) return;
        var pass = allow.toArray(Hit[]::new);
        long view = camera, enqueued = System.nanoTime();
        ctx.executor().execute(() -> publish(pass, rev, stamp, view, snapshot, enqueued));
    }

    private void finishGrant(long ns) {
        if (reused != 0) reusedColumns.add(reused);
        if (visited != 0) visits.add(visited);
        if (enclosed != 0) blocked.add(enclosed);
        if (faceCount != 0) faceSkips.add(faceCount);
        if (grouped != 0) slabs.add(grouped);
        if (outside != 0) coneSkips.add(outside);
        if (sight.rayCount != 0) rays.add(sight.rayCount);
        reused = visited = enclosed = faceCount = grouped = outside = 0;
        sight.rayCount = 0;
        stateReads.add(sight.reads);
        shadowSkips.add(sight.rejected);
        sight.reads = sight.rejected = 0;
        sight.cached = null;
        Arrays.fill(sight.recent, null);
        allow.clear();
        traceNs.add(ns);
    }

    // 地表稀疏矿物在升序列表末尾。先查眼位附近的短尾，避免等待整座深洞扫完。
    private void scanSkyline(long start, long limit) {
        if (skyline == null) {
            skyline = columns.values().iterator();
            refreshSkyline = false;
        }
        int n = 0;
        while (skyline.hasNext()) {
            Tracked c = skyline.next();
            Column col = c.shared.column;
            int low = ((int) Math.floor(oy) - NEAR_RADIUS - col.minimum) << 8;
            // 两个索引互不包含，前者命中也要检查后者。
            boolean tried = scanTop(c, c.additions, low) | scanTop(c, col.ores, low);
            if ((tried || (++n & 7) == 0) && System.nanoTime() - start >= limit) return;
        }
        skyline = null;
    }

    private boolean scanTop(Tracked c, int[] ores, int low) {
        int n = ores.length, high = low + ((2 * NEAR_RADIUS + 1) << 8);
        if (n == 0 || ores[n - 1] < low || ores[n - 1] >= high || n > 8 && ores[n - 9] >= low)
            return false;
        for (int j = n - 1; j >= 0 && ores[j] >= low; j--) check(c, ores[j], null);
        return true;
    }

    private void resumeSweep(long start, long allowance) {
        int steps = 0;
        int eyeY = (int) Math.floor(oy);
        do {
            // 空列和命中缓存的列也算一步，大量空列不能绕过时间片。
            if (sweepColumn == null || cursor >= indices.length) {
                if (!advanceColumn()) return;
                if (indices.length == 0) continue;
            }
            if (skipCandidateGroup()) continue;

            int offset = cursor++;
            int index = indices[offset];
            if (sweepColumn.localPass == passId) scanEye = -1;
            if (facesAway(sweepColumn, offset, index)) {
                faceCount++;
                continue;
            }
            if (!checkedNearby(sweepColumn, offset, index, eyeY)) check(sweepColumn, index, indices);
        } while (++steps < SWEEP_LIMIT && ((steps & 3) != 0 || System.nanoTime() - start < allowance));
    }

    // 仅在上一列完整扫完、眼位与边界都未变时记录否定结果。局部检查不能代表整列。
    private boolean advanceColumn() {
        if (sweepColumn != null && scanEye == camera && sweepColumn.border == scanBorder
                && sweepColumn.disclosed.isEmpty()) {
            sweepColumn.negativeEye = scanEye;
            sweepColumn.negativeBorder = scanBorder;
        }
        sweepColumn = null;
        indices = Column.EMPTY;
        if (!sweep.hasNext()) {
            sweep = null;
            pending = again ? 1 : 0;
            return false;
        }

        Tracked column = sweep.next();
        cursor = 0;
        scanBorder = column.border;
        if (column.negativeEye == camera && column.negativeBorder == scanBorder) {
            reused++;
            return true;
        }
        sweepColumn = column;
        boolean partial = incremental || column.localPass == passId || !column.disclosed.isEmpty();
        scanEye = partial ? -1 : camera;
        indices = exposed(column);
        return true;
    }

    // 同段至少三个候选才值得做整段剔除。索引有序，只在进入这一段时尝试一次。
    private boolean skipCandidateGroup() {
        int section = indices[cursor] >>> 12;
        if (cursor > 0 && (indices[cursor - 1] >>> 12) == section) return false;
        if (cursor + 2 >= indices.length || (indices[cursor + 2] >>> 12) != section) return false;
        if (!skipSection(sweepColumn, section)) return false;

        int end = Arrays.binarySearch(indices, cursor + 3, indices.length, (section + 1) << 12);
        int next = end < 0 ? ~end : end;
        grouped += next - cursor;
        cursor = next;
        return true;
    }

    private boolean facesAway(Tracked column, int offset, int index) {
        // 旧游标和新露出面不能混用。失效时交给 check 重新检查六邻居。
        if (indices != column.exposed || column.validated != column.border
                || column.disclosed.contains(index)) return false;
        int x = column.blockX(index), y = column.blockY(index), z = column.blockZ(index);
        int toward = (ox < x ? OreSurface.WEST : ox > x + 1 ? OreSurface.EAST : 0)
                | (oy < y ? OreSurface.DOWN : oy > y + 1 ? OreSurface.UP : 0)
                | (oz < z ? OreSurface.NORTH : oz > z + 1 ? OreSurface.SOUTH : 0);
        return toward != 0 && (column.faces[offset] & toward) == 0;
    }

    private boolean checkedNearby(Tracked column, int offset, int index, int eyeY) {
        return column.localPass == passId && indices == column.exposed
                && offset < column.localPrefix && Math.abs(column.blockY(index) - eyeY) <= NEAR_RADIUS;
    }

    // 开口和矿物可以分属不同列。近处搜索只抢先检查，超出窗口的矿物由完整遍历覆盖。
    private void nearby(long start, long allowance, boolean nearestFirst) {
        int x = (int) Math.floor(ox), y = (int) Math.floor(oy), z = (int) Math.floor(oz);
        int resume = nextNearby;
        nextNearby = -1;
        Tracked nearest = null;
        int nearestIndex = -1;
        double bestDistance = Double.POSITIVE_INFINITY;

        // 首轮只挑一个最近的目标，无需排序。继续上次未完成的窗口时跳过挑选。
        int firstPass = nearestFirst && resume < 0 ? 0 : 1;
        for (int pass = firstPass; pass < 2; pass++) {
            boolean picking = pass == 0;
            int visitedHere = 0;
            search:
            for (int slot = Math.max(0, resume); slot < 9; slot++) {
                // 两轴都按中心、正向、负向访问。
                int dx = (slot % 3 + 1) % 3 - 1, dz = (slot / 3 + 1) % 3 - 1;
                int cx = (x >> 4) + dx, cz = (z >> 4) + dz;
                if (cx < ((x - NEAR_RADIUS) >> 4) || cx > ((x + NEAR_RADIUS) >> 4)
                        || cz < ((z - NEAR_RADIUS) >> 4) || cz > ((z + NEAR_RADIUS) >> 4)) continue;
                Tracked column = columns.get(key(cx, cz));
                if (column == null) continue;

                // 共享矿位和新增矿位各自有序，空高度带不必构建表面索引。
                int low = (y - NEAR_RADIUS - column.shared.column.minimum) << 8;
                if (belowWindow(column.shared.column.ores, low) && belowWindow(column.additions, low)) continue;
                int[] candidates = exposed(column);
                int from = Arrays.binarySearch(candidates, slot == resume ? Math.max(nextIndex, low) : low);
                if (from < 0) from = ~from;
                boolean trackPrefix = !picking && slot != resume;
                if (trackPrefix) {
                    column.localPass = passId;
                    column.localPrefix = from;
                }
                for (int offset = from; offset < candidates.length; offset++) {
                    int index = candidates[offset];
                    int blockY = column.blockY(index);
                    if (blockY > y + NEAR_RADIUS) break;
                    if (Math.abs(blockY - y) <= NEAR_RADIUS) {
                        if (picking) {
                            double sx = column.blockX(index) + .5 - ox;
                            double sy = blockY + .5 - oy;
                            double sz = column.blockZ(index) + .5 - oz;
                            double distance = sx * sx + sy * sy + sz * sz;
                            if (distance < bestDistance && !column.disclosed.contains(index)) {
                                bestDistance = distance;
                                nearest = column;
                                nearestIndex = index;
                            }
                        } else if (column != nearest || index != nearestIndex) {
                            check(column, index, candidates);
                        }
                    }
                    if (trackPrefix) column.localPrefix++;
                    if (++visitedHere >= NEAR_LIMIT
                            || ((visitedHere & 7) == 0 && System.nanoTime() - start >= allowance * 2 / 3)) {
                        if (!picking && !allow.isEmpty()) {
                            nextNearby = slot;
                            nextIndex = index + 1;
                        }
                        break search;
                    }
                }
            }
            if (picking) {
                if (nearest != null) check(nearest, nearestIndex, nearest.exposed);
                if (!allow.isEmpty() || nearest == null && visitedHere < 8) return;
            }
        }
    }

    private static boolean belowWindow(int[] sorted, int low) {
        return sorted.length == 0 || sorted[sorted.length - 1] < low;
    }

    boolean hasReveals() {
        return !allow.isEmpty();
    }

    void check(Tracked c, int i, int[] validated) {
        if (c.disclosed.contains(i)) {
            if (c == sweepColumn) scanEye = -1;
            return;
        }
        int x = c.blockX(i), y = c.blockY(i), z = c.blockZ(i);
        // 有效表面已检查过六邻居。开口提示和过期游标仍需重新检查。
        if (incremental && !affected(x, y, z, hx, hy, hz)) {
            outside++;
            return;
        }
        int id = c.get(i);
        if (id < 0 || mask[id] == 0) return;
        if ((validated != c.exposed || c.validated != c.border) && sight.sealed(x, y, z)) {
            enclosed++;
            return;
        }
        visited++;
        if (sight.visible(x, y, z)) {
            if (c == sweepColumn) scanEye = -1;
            allow.add(new Hit(c, i, new BlockPos(x, y, z), id, false));
        }
    }

    private void publish(Hit[] list, long rev, long stamp, long view, Eye ticket, long enqueued) {
        long delay = System.nanoTime() - enqueued;
        writes.increment();
        queueNs.add(delay);
        maxQueue.accumulate(delay);
        if (closed || revision != rev || geometry != stamp || camera != view || ticket != latest) {
            stale.increment();
            if (!closed) {
                // 只重试位置，不继承旧的公开许可。
                invalidateSight(Long.MIN_VALUE);
                for (Hit h : list) prioritize(key(h.pos().getX() >> 4, h.pos().getZ() >> 4));
                revision++;
            }
            return;
        }
        Publication.send(this, list);
    }

    void rulesChanged() {
        var context = ctx;
        if (context == null || closed) return;
        context.executor().execute(() -> {
            if (closed) return;
            geometry++;
            changedAt = Long.MIN_VALUE;
            invalidateSight(Long.MIN_VALUE);
            revision++;
        });
    }

    void invalidateNegative() {
        scanEye = -1;
    }
}
