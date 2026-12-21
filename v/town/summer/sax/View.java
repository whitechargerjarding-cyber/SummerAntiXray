package town.summer.sax;

import static town.summer.sax.SummerAntiXray.*;

import io.netty.channel.*;

import it.unimi.dsi.fastutil.ints.*;

import net.minecraft.core.*;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.level.block.Block;

import town.summer.sax.Publication.Hit;

import java.util.*;
import java.util.concurrent.*;

/**
 * Per connection. Netty owns the projected state. The entity scheduler owns traversal cursors and
 * eye calculations, publishing only revision-checked results.
 */
final class View extends ChannelOutboundHandlerAdapter {
    static long key(int x, int z) {
        return (long) x << 32 | (z & 0xffffffffL);
    }

    final SummerAntiXray plugin;
    volatile int[] mask;
    final ConcurrentHashMap<Long, Tracked> columns = new ConcurrentHashMap<>();
    volatile long revision;
    volatile long geometry;
    volatile long arrivals;
    private long received;
    volatile boolean closed;
    volatile int pending;
    volatile String dimension;
    volatile boolean protecting;
    volatile ChannelHandlerContext ctx;
    int low, sectionCount;
    // Player scheduler only. Confirm the same gap twice before a targeted resend.
    long gap = Long.MIN_VALUE;
    volatile Object ticker;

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

    // Placement may replace a previously known ore with the same ID inside a single server batch.
    void placed(String world, int x, int y, int z, int id) {
        if (!protecting || !world.equals(dimension)) return;
        long k = key(x >> 4, z >> 4);
        Tracked t = columns.get(k);
        if (t == null || t.disclosed.isEmpty()) return;
        int i = t.index(x, y, z);
        if (!t.disclosed.contains(i) || ctx == null) return;
        ctx.executor()
                .execute(
                        () -> {
                            if (closed
                                    || columns.get(k) != t
                                    || !t.disclosed.contains(i)
                                    || !plugin.ores.same(t.get(i), id)) return;
                            revoke(t, i);
                            prioritize(k);
                            revision++;
                            ctx.writeAndFlush(
                                    new ClientboundBlockUpdatePacket(
                                            new BlockPos(x, y, z), Block.stateById(mask[id])));
                        });
    }

    void close() {
        closed = true;
        var c = ctx;
        if (c != null)
            c.executor()
                    .execute(
                            () -> {
                                clear();
                                if (c.pipeline().context(this) != null) c.pipeline().remove(this);
                            });
    }

    void clear() {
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
        invalidate(x - 1, z);
        invalidate(x + 1, z);
        invalidate(x, z - 1);
        invalidate(x, z + 1);
    }

    void forget(int x, int z) {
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
            c.write(Projection.map(this, msg), promise);
        } catch (Throwable e) {
            errors.increment();
            promise.tryFailure(e);
            plugin.getLogger()
                    .log(java.util.logging.Level.SEVERE, "SAX projection failed，已断开异常连接", e);
            c.close();
        }
    }

    // Only columns with a real ore on this client. COW membership within
    // a column, outbound event loop is the only writer.
    final Set<Tracked> active = ConcurrentHashMap.newKeySet();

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

    private final VisibilityReview review = new VisibilityReview(this);

    void invalidateSight(long cell) {
        review.invalidate(cell);
    }

    private long last = -1;
    double ox, oy, oz;
    private volatile long camera;
    private int missed, at;
    private Budget.Slice previous;
    private long queued;
    private Iterator<Tracked> sweep, skyline;
    private boolean refreshSkyline;
    private Tracked work;
    private long scanEye = -1, scanBorder;
    // Per-grant counts, published together rather than touching a shared
    // counter for every ore in a busy column.
    private int faceCount;
    private int reused, visited, enclosed, grouped, outside;
    private int[] indices = Column.EMPTY;
    private boolean again, yieldedSweep;
    // Concurrent edits in a distant lane must not displace a local opening.
    // Only the event loop publishes hints. The scheduler drains them atomically.
    private final java.util.concurrent.atomic.AtomicLong urgent =
            new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    volatile long eyeColumn = Long.MIN_VALUE;

    static int distance(long a, long b) {
        if (a == Long.MIN_VALUE || b == Long.MIN_VALUE) return Integer.MAX_VALUE;
        return Math.max(Math.abs((int) (a >> 32) - (int) (b >> 32)), Math.abs((int) a - (int) b));
    }

    void prioritize(long k) {
        long eye = eyeColumn, prev = urgent.get();
        if (prev == Long.MIN_VALUE || distance(k, eye) <= distance(prev, eye)) urgent.set(k);
        else urgent.compareAndSet(Long.MIN_VALUE, k);
    }

    private final ArrayList<Hit> allow = new ArrayList<>();
    // Coalesce geometry changes. Never cache an entire ray or infer visibility from a hint.
    private final OpeningSearch search = new OpeningSearch();
    private final java.util.concurrent.atomic.AtomicLong opened =
            new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

    void opening(BlockPos p) {
        long prior = opened.get();
        if (prior == Long.MIN_VALUE || distanceSq(p.asLong()) < distanceSq(prior))
            opened.set(p.asLong());
    }

    private double distanceSq(long p) {
        double a = BlockPos.getX(p) + .5 - ox,
                b = BlockPos.getY(p) + .5 - oy,
                d = BlockPos.getZ(p) + .5 - oz;
        return a * a + b * b + d * d;
    }

    private int[] exposed(Tracked column) {
        enclosed += column.refreshExposure(plugin, sight);
        return column.exposed;
    }

    volatile long changedAt = Long.MIN_VALUE, changedCell;
    private boolean incremental;
    private double hx, hy, hz;

    // A newly clear segment must have intersected the edited voxel, or
    // the edit changed a face of the target. For any t in [0,1], this
    // requires |t * targetCenter - holeCenter| <= 1 in each eye-relative
    // coordinate. Bounding the three pairwise determinants avoids division.
    boolean affected(int x, int y, int z, double hx, double hy, double hz) {
        double a = x + .5 - ox, b = y + .5 - oy, c = z + .5 - oz;
        double u = Math.abs(a), v = Math.abs(b), w = Math.abs(c);
        return Math.abs(a * hy - b * hx) <= u + v + 1e-6
                && Math.abs(a * hz - c * hx) <= u + w + 1e-6
                && Math.abs(b * hz - c * hy) <= v + w + 1e-6;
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
        // Do not project the destination against the previous tick's wall during a teleport.
        if (jump) {
            review.prioritize(Long.MIN_VALUE);
            skyline = null;
            search.clear();
            opened.set(Long.MIN_VALUE);
            sweep = null;
            work = null;
            indices = Column.EMPTY;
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
            // Every ray starts here. A full blocker rejects all destinations except
            // its own voxel (the original DDA tests that before checking the shape).
            int ex = (int) Math.floor(x), ey = (int) Math.floor(y), ez = (int) Math.floor(z);
            int eye = get(ex, ey, ez);
            sight.eyeClear =
                    eye >= 0 && plugin.shapes[eye] != null && plugin.shapes[eye].length == 0;
            boolean solid = eye >= 0 && plugin.shapes[eye] == null && mask[eye] == 0;
            if (review.pending()) review.resume(start, allowance, solid);
            if (reviewOnly) {
                pending = 0;
                return;
            }
            if (solid) {
                work = null;
                indices = Column.EMPTY;
                sweep = null;
                skyline = null;
                refreshSkyline = false;
                again = false;
                pending = 0;
                opened.set(Long.MIN_VALUE);
                search.clear();
                return;
            }
            if (sweep == null) {
                sweep = columns.values().iterator();
                again = false;
            }
            // One bounded local pass before resuming the circular sweep, even when eyes keep
            // moving.
            long focus = urgent.getAndSet(Long.MIN_VALUE);
            // Prefix deduplication is valid for this slice only. A neighbor arriving
            // later may change both the filtered list and a previously unknown path.
            passId++;
            long hole = opened.getAndSet(Long.MIN_VALUE);
            // A deferred hint gets the first look on the next existing grant.
            // Fresh openings still give the nearest candidate priority.
            if (hole != Long.MIN_VALUE) {
                search.start(hole);
                if (local && !yieldedSweep) search.checkNear(this);
            }
            // Fresh near hits still win. A spent grant cannot consume the remaining
            // bands or lose an already ranked candidate. A newer hole supersedes it.
            boolean aiming =
                    search.pending()
                            && allow.isEmpty()
                            && (hole == Long.MIN_VALUE || !yieldedSweep);
            if (aiming && search.resume(this, start, allowance)) search.clear();
            if (!allow.isEmpty()) review.prioritize(allow.getFirst().pos().asLong());
            // A timed-out search must not start a cold nine-column pass anyway.
            if (!search.pending()
                    && allow.isEmpty()
                    && (nextNearby >= 0
                            || yieldedSweep
                            || distance(focus, eyeColumn) <= 1
                            || priorityEye != eyeSerial)) {
                priorityEye = eyeSerial;
                nearby(start, allowance, local && !yieldedSweep);
            }
            // An opening can produce immediate hits while the background sweep is
            // still long. Publish before another batch of far rays. Never yield two
            // consecutive granted turns, even if near edits arrive continuously.
            yieldedSweep =
                    !yieldedSweep
                            && (local && !allow.isEmpty()
                                    || aiming && System.nanoTime() - start >= allowance);
            if (!yieldedSweep) {
                // Only borrow from this grant, leaving the regular sweep its turn.
                if ((refreshSkyline || skyline != null)
                        && System.nanoTime() - start < allowance / 3)
                    scanSkyline(start, allowance / 3);
                resumeSweep(start, allowance, y);
                if (sweep == null) skyline = null;
            }
        } finally {
            review.appendTo(allow);
            if (!allow.isEmpty()) {
                var pass = allow.toArray(Hit[]::new);
                long view = camera, enqueued = System.nanoTime();
                ctx.executor().execute(() -> publish(pass, r, stamp, view, snapshot, enqueued));
            }
            long ns = System.nanoTime() - start;
            if (reused != 0) {
                reusedColumns.add(reused);
                reused = 0;
            }
            if (visited != 0) {
                visits.add(visited);
                visited = 0;
            }
            if (enclosed != 0) {
                blocked.add(enclosed);
                enclosed = 0;
            }
            if (faceCount != 0) {
                faceSkips.add(faceCount);
                faceCount = 0;
            }
            if (grouped != 0) {
                slabs.add(grouped);
                grouped = 0;
            }
            if (outside != 0) {
                coneSkips.add(outside);
                outside = 0;
            }
            if (sight.rayCount != 0) {
                rays.add(sight.rayCount);
                sight.rayCount = 0;
            }
            stateReads.add(sight.reads);
            shadowSkips.add(sight.rejected);
            sight.reads = sight.rejected = 0;
            sight.cached = null;
            Arrays.fill(sight.recent, null);
            allow.clear();
            traceNs.add(ns);
            slice.charge(ns);
            if (sweep == null && !review.pending()) queued = 0;
        }
    }

    // A high, sparse outcrop may be behind tens of thousands of lower ores in
    // sweep order. Inspect only the short top tail at eye height. No surface
    // rebuild, per-player index or permission to reveal from this hint.
    private void scanSkyline(long start, long limit) {
        if (skyline == null) {
            skyline = columns.values().iterator();
            refreshSkyline = false;
        }
        int n = 0;
        while (skyline.hasNext()) {
            Tracked c = skyline.next();
            Column col = c.shared.column;
            int low = ((int) Math.floor(oy) - 12 - col.minimum) << 8;
            boolean tried = top(c, c.additions, low) | top(c, col.ores, low);
            if ((tried || (++n & 7) == 0) && System.nanoTime() - start >= limit) return;
        }
        skyline = null;
    }

    private boolean top(Tracked c, int[] ores, int low) {
        int n = ores.length, high = low + (25 << 8);
        if (n == 0 || ores[n - 1] < low || ores[n - 1] >= high || n > 8 && ores[n - 9] >= low)
            return false;
        for (int j = n - 1; j >= 0 && ores[j] >= low; j--) check(c, ores[j], null);
        return true;
    }

    private void resumeSweep(long start, long allowance, double y) {
        int n = 0;
        do {
            if (work == null || at >= indices.length) {
                if (work != null
                        && scanEye == camera
                        && work.border == scanBorder
                        && work.disclosed.isEmpty()) {
                    work.negativeEye = scanEye;
                    work.negativeBorder = scanBorder;
                }
                work = null;
                indices = Column.EMPTY;
                if (!sweep.hasNext()) {
                    sweep = null;
                    pending = again ? 1 : 0;
                    break;
                }
                work = sweep.next();
                at = 0;
                scanBorder = work.border;
                if (work.negativeEye == camera && work.negativeBorder == scanBorder) {
                    reused++;
                    work = null;
                    continue;
                }
                scanEye =
                        incremental || work.localPass == passId || !work.disclosed.isEmpty()
                                ? -1
                                : camera;
                indices = exposed(work);
            }
            if (at < indices.length) {
                int section = indices[at] >>> 12;
                if ((at == 0 || (indices[at - 1] >>> 12) != section)
                        && at + 2 < indices.length
                        && (indices[at + 2] >>> 12) == section
                        && sight.buried(
                                work.worldKey.x() << 4,
                                work.shared.column.minimum + (section << 4),
                                work.worldKey.z() << 4)) {
                    int first = at;
                    int end =
                            Arrays.binarySearch(
                                    indices, at + 3, indices.length, (section + 1) << 12);
                    at = end < 0 ? ~end : end;
                    grouped += at - first;
                    continue;
                }
                int offset = at++, i = indices[offset];
                if (work.localPass == passId) scanEye = -1;
                // Entering this cube must cross one of the faces toward the eye.
                // A stale index can never grant or deny visibility.
                if (indices == work.exposed
                        && work.validated == work.border
                        && !work.disclosed.contains(i)) {
                    int x = (work.worldKey.x() << 4) + (i & 15);
                    int z = (work.worldKey.z() << 4) + ((i >> 4) & 15);
                    int h = work.shared.column.minimum + (i >> 8);
                    int toward =
                            (ox < x ? 1 : ox > x + 1 ? 2 : 0)
                                    | (oy < h ? 4 : oy > h + 1 ? 8 : 0)
                                    | (oz < z ? 16 : oz > z + 1 ? 32 : 0);
                    if (toward != 0 && (work.faces[offset] & toward) == 0) {
                        faceCount++;
                        continue;
                    }
                }
                if (work.localPass != passId
                        || indices != work.exposed
                        || offset >= work.localPrefix
                        || Math.abs(work.shared.column.minimum + (i >> 8) - (int) Math.floor(y))
                                > 12) check(work, i, indices);
            }
        } while (++n < 768 && ((n & 3) != 0 || System.nanoTime() - start < allowance));
    }

    private long passId, eyeSerial, priorityEye = -1;
    // A newly opened sightline need not end in the column that contained the wall.
    // Bound the fast pass by distance, candidate count and time. The normal sweep
    // still covers every sent column, including candidates outside this window.
    // Continue a productive but truncated local pass. Disclosures already
    // queued in the previous grant must not spend the quota again.
    private int nextNearby = -1, nextIndex;

    private void nearby(long start, long allowance, boolean nearestFirst) {
        int x = (int) Math.floor(ox), y = (int) Math.floor(oy), z = (int) Math.floor(oz);
        // Keep only one candidate, never sort or copy the neighborhood. If it
        // passes the normal check, resume the full near pass on the next turn.
        Tracked nearest = null;
        int index = -1;
        double best = Double.POSITIVE_INFINITY;
        int quota = 0;
        int resume = nextNearby;
        nextNearby = -1;
        for (int pass = nearestFirst && resume < 0 ? 0 : 1; pass < 2; pass++) {
            search:
            for (int n = Math.max(0, resume); n < 9; n++) {
                int dx = (n % 3 + 1) % 3 - 1, dz = (n / 3 + 1) % 3 - 1;
                int cx = (x >> 4) + dx, cz = (z >> 4) + dz;
                if (cx < ((x - 12) >> 4)
                        || cx > ((x + 12) >> 4)
                        || cz < ((z - 12) >> 4)
                        || cz > ((z + 12) >> 4)) continue;
                Tracked c = columns.get(key(cx, cz));
                if (c == null) continue;
                int low = (y - 12 - c.shared.column.minimum) << 8;
                // Both indexes are sorted, even on a cold patched surface.
                // Do not materialize a deep cave just to search an empty band.
                int[] base = c.shared.column.ores, extra = c.additions;
                if ((base.length == 0 || base[base.length - 1] < low)
                        && (extra.length == 0 || extra[extra.length - 1] < low)) continue;
                int[] candidates = exposed(c);
                int from =
                        Arrays.binarySearch(
                                candidates, n == resume ? Math.max(nextIndex, low) : low);
                if (from < 0) from = ~from;
                if (pass == 1 && n != resume) {
                    c.localPass = passId;
                    c.localPrefix = from;
                }
                for (int j = from; j < candidates.length; j++) {
                    int i = candidates[j];
                    int by = c.shared.column.minimum + (i >> 8);
                    if (by > y + 12) break;
                    if (Math.abs(by - y) <= 12) {
                        if (pass == 0) {
                            double a = (cx << 4) + (i & 15) + .5 - ox,
                                    b = by + .5 - oy,
                                    d = (cz << 4) + ((i >> 4) & 15) + .5 - oz;
                            double dist = a * a + b * b + d * d;
                            if (dist < best && !c.disclosed.contains(i)) {
                                best = dist;
                                nearest = c;
                                index = i;
                            }
                        } else if (c != nearest || i != index) check(c, i, candidates);
                    }
                    if (pass == 1 && n != resume) c.localPrefix++;
                    if (++quota >= 96
                            || ((quota & 7) == 0
                                    && System.nanoTime() - start >= allowance * 2 / 3)) {
                        if (pass == 1 && !allow.isEmpty()) {
                            nextNearby = n;
                            nextIndex = i + 1;
                        }
                        break search;
                    }
                }
            }
            if (pass == 0) {
                if (nearest != null) check(nearest, index, nearest.exposed);
                if (!allow.isEmpty() || nearest == null && quota < 8) return;
                quota = 0;
            }
        }
    }

    boolean hasReveals() {
        return !allow.isEmpty();
    }

    void check(Tracked c, int i, int[] validated) {
        if (c.disclosed.contains(i)) {
            if (c == work) scanEye = -1;
            return;
        }
        int id = c.get(i);
        if (id < 0 || mask[id] == 0) return;
        int x = (c.worldKey.x() << 4) + (i & 15),
                z = (c.worldKey.z() << 4) + ((i >> 4) & 15),
                y = c.shared.column.minimum + (i >> 8);
        // Current surfaces have already passed the six-neighbor test. Raw opening
        // hints and stale sweep cursors still require the full check.
        if (incremental && !affected(x, y, z, hx, hy, hz)) {
            outside++;
            return;
        }
        if ((validated != c.exposed || c.validated != c.border) && sight.sealed(x, y, z)) {
            enclosed++;
            return;
        }
        visited++;
        if (sight.visible(x, y, z)) {
            if (c == work) scanEye = -1;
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
                // Retry only by re-tracing. Never trust the obsolete hit.
                invalidateSight(Long.MIN_VALUE);
                for (Hit h : list) prioritize(key(h.pos().getX() >> 4, h.pos().getZ() >> 4));
                revision++;
            }
            return;
        }
        Publication.send(this, list);
    }

    // Separate scratch space for scheduler and outbound re-sends. Both use the
    // same shape tests on already received columns. No world access on Netty.
    record Eye(double x, double y, double z) {}

    volatile Eye latest;

    void rulesChanged() {
        var context = ctx;
        if (context == null || closed) return;
        context.executor()
                .execute(
                        () -> {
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

    final Sight sight;

    private int get(int x, int y, int z) {
        return sight.get(x, y, z);
    }
}
