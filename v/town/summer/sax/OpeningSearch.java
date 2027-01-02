package town.summer.sax;

import static town.summer.sax.ProjectionStats.openingChecks;
import static town.summer.sax.ProjectionStats.openingHits;
import static town.summer.sax.View.key;

import net.minecraft.core.BlockPos;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongArray;

/** 从开口方向选出优先检查的矿位。跨时间片只保留搜索进度和坐标，通视必须现算。 */
final class OpeningSearch {
    private static final int BANDS = 8;
    private static final int CANDIDATES = 128;
    private static final long NONE = Long.MIN_VALUE;
    // Netty 写入坐标，玩家调度器取走。只有最近开口可以启动远处搜索。
    private final AtomicLongArray holes = new AtomicLongArray(new long[]{NONE, NONE, NONE});
    private long hole = NONE;
    private int nextBand, remaining;
    private double bestAlignment;
    private long target;

    void offer(BlockPos pos, View.Eye eye) {
        if (eye == null) return;
        long candidate = pos.asLong();
        double distance = distanceSq(candidate, eye);
        for (int i = 0; i < holes.length(); i++) {
            long prior = holes.get(i);
            if (prior == candidate) return;
            if (prior == NONE) {
                holes.set(i, candidate);
                return;
            }
            double previous = distanceSq(prior, eye);
            if (distance < previous) {
                long displaced = holes.getAndSet(i, candidate);
                if (displaced == NONE) return;
                candidate = displaced;
                distance = previous;
            }
            // 额外两个位置只用于近处探测，避免远处的频繁变化占槽。
            if (distance > 3 * 8 * 8) return;
        }
    }

    private static double distanceSq(long p, View.Eye eye) {
        double x = BlockPos.getX(p) + .5 - eye.x();
        double y = BlockPos.getY(p) + .5 - eye.y();
        double z = BlockPos.getZ(p) + .5 - eye.z();
        return x * x + y * y + z * z;
    }

    void discardHints() {
        for (int i = 0; i < holes.length(); i++) holes.set(i, NONE);
    }

    boolean take(View view, boolean local, long start, long allowance) {
        boolean started = false;
        // Netty 可能在上轮取走前一个位置之后才写入后一个位置，不能遇空就停。
        for (int i = 0; i < holes.length(); i++) {
            if (holes.get(i) == NONE) continue;
            long pos = holes.getAndSet(i, NONE);
            if (pos == NONE) continue;
            if (!started) start(pos);
            if (local && (!started || System.nanoTime() - start < allowance)) checkNear(view, pos);
            started = true;
        }
        return started;
    }

    boolean pending() {
        return hole != NONE;
    }

    // 复核分配时间时，刚收到、尚未被 take 取走的开口也要留出搜索时间。
    boolean hasWork() {
        if (pending()) return true;
        for (int i = 0; i < holes.length(); i++)
            if (holes.get(i) != NONE) return true;
        return false;
    }

    void clear() {
        hole = NONE;
    }

    private void start(long position) {
        hole = position;
        nextBand = 1;
        remaining = CANDIDATES;
        bestAlignment = 0;
        target = NONE;
    }

    // 返回 false 表示预算用尽，保留游标，下次从尚未检查的高度带继续。
    boolean resume(View view, long start, long allowance) {
        double dx = BlockPos.getX(hole) + .5 - view.ox;
        double dy = BlockPos.getY(hole) + .5 - view.oy;
        double dz = BlockPos.getZ(hole) + .5 - view.oz;
        double step = Math.max(Math.abs(dx), Math.abs(dz));
        if (step < .5 || step > 12) return true;
        if (Math.abs(dy) < .5) dy = 0; // 开口横跨眼位高度，允许水平延伸。

        while (nextBand <= BANDS) {
            if (System.nanoTime() - start >= allowance) return false;
            double scale = 16 * nextBand++ / step;
            int cx = (int) Math.floor(view.ox + dx * scale) >> 4;
            int cz = (int) Math.floor(view.oz + dz * scale) >> 4;
            Tracked column = view.columns.get(key(cx, cz));
            if (column == null) break;
            double height = view.oy + dy * scale - column.shared.column.minimum;
            double radius = 16 + scale * .5;
            int low = (int) Math.floor(height - radius) << 8;
            int high = (int) Math.ceil(height + radius) << 8;
            if (rankBand(view, column, low, high, dx, dy, dz)) break;
        }
        // 排序完成后即使没有时间做射线，下次也只需重新核对目标。
        nextBand = BANDS + 1;
        if (target == NONE) return true;
        if (System.nanoTime() - start >= allowance) return false;

        int x = BlockPos.getX(target), y = BlockPos.getY(target), z = BlockPos.getZ(target);
        Tracked chosen = view.columns.get(key(x >> 4, z >> 4));
        if (chosen == null) return true;
        openingChecks.increment();
        view.check(chosen, chosen.index(x, y, z), null);
        if (view.hasReveals()) openingHits.increment();
        return true;
    }

    // 候选额度耗尽或找到正对水平开口的目标时结束整个搜索。
    private boolean rankBand(View view, Tracked column, int low, int high, double dx, double dy, double dz) {
        // 表面索引还没准备好时先查新增矿，再查共享矿位。三种列表都按高度排序。
        var edits = column.edits;
        int[] surface = column.openingCandidates();
        int[] main = surface == null ? column.shared.column.ores : surface;
        int[] additions = surface == null ? column.additions : Column.EMPTY;
        for (int pass = additions.length == 0 ? 1 : 0; pass < 2; pass++) {
            int[] band = pass == 0 ? additions : main;
            int first = Arrays.binarySearch(band, low);
            if (first < 0) first = ~first;
            for (int offset = first; offset < band.length && band[offset] < high; offset++) {
                if (--remaining < 0) return true;
                int index = band[offset];
                if (column.disclosed.contains(index)) continue;
                if (edits != null && view.mask[column.shared.column.state(index, edits)] == 0) continue;

                int bx = column.blockX(index), by = column.blockY(index), bz = column.blockZ(index);
                double x = bx + .5 - view.ox, y = by + .5 - view.oy, z = bz + .5 - view.oz;
                double dot = x * dx + y * dy + z * dz;
                if (dot <= 0) continue;
                // 开口方向固定，比较夹角余弦的平方可省去开方和公共分母。
                double alignment = dot * dot / (x * x + y * y + z * z);
                if (alignment <= bestAlignment) continue;
                bestAlignment = alignment;
                target = BlockPos.asLong(bx, by, bz);
                if (dy == 0 && Math.abs(y) < .5 && Math.abs(x * dz - z * dx) < 1e-7) return true;
            }
        }
        return false;
    }

    // 先沿主轴试探墙后四格，找到矿物仍要走完整的通视检查。
    private static void checkNear(View view, long hole) {
        int x = BlockPos.getX(hole), y = BlockPos.getY(hole), z = BlockPos.getZ(hole);
        double dx = x + .5 - view.ox, dy = y + .5 - view.oy, dz = z + .5 - view.oz;
        double longest = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        if (longest < .5 || longest > 8) return;
        int stepX = Math.abs(dx) == longest ? (dx < 0 ? -1 : 1) : 0;
        int stepY = stepX == 0 && Math.abs(dy) == longest ? (dy < 0 ? -1 : 1) : 0;
        int stepZ = stepX == 0 && stepY == 0 ? (dz < 0 ? -1 : 1) : 0;
        for (int i = 0; i < 4; i++) {
            x += stepX;
            y += stepY;
            z += stepZ;
            int id = view.sight.get(x, y, z);
            if (id < 0) return;
            if (view.mask[id] != 0) {
                var column = view.sight.cached;
                view.check(column, column.index(x, y, z), null);
                return;
            }
            if (view.plugin.shapes[id] == null) return;
        }
    }
}
