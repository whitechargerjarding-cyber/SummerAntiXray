package town.summer.sax;

import static town.summer.sax.ProjectionStats.reviews;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import net.minecraft.core.BlockPos;

import town.summer.sax.Publication.Hit;

import java.util.ArrayList;
import java.util.Iterator;

/** The event loop only invalidates. The entity scheduler owns the cursor and pending hides. */
final class VisibilityReview {
    private final View view;
    private final ArrayList<Hit> hide = new ArrayList<>();
    private final LongArrayList gaps = new LongArrayList(0);
    private Iterator<Tracked> cursor;
    private IntIterator members;
    private Tracked current;
    private long reviewStamp;
    // Event loop writes the coordinate before the counter. If several
    // obstructions coalesce, the review must cover the whole public set.
    private volatile long editAt = -1, editCell, editEnd, obstructions;
    private final EditBounds bounds = new EditBounds();

    void invalidate(long cell, long end) {
        editAt = -1;
        editCell = cell;
        editEnd = end;
        editAt = obstructions + 1;
        obstructions++;
    }

    private boolean localReview;
    private boolean reviewDue;
    // Only a scheduling hint. Never retain the column or a past visibility result.
    private long lastOpeningHit = Long.MIN_VALUE, reviewedHit = Long.MIN_VALUE;

    VisibilityReview(View view) {
        this.view = view;
    }

    boolean pending() {
        return reviewDue || cursor != null;
    }

    void prioritize(long position) {
        lastOpeningHit = position;
    }

    void schedule(boolean moved, double x, double y, double z) {
        long damage = obstructions;
        if (moved || damage != reviewStamp) {
            // 仅复用眼位不动时的同一批变更。跨包、重发和卸载仍复核全部公开矿物。
            long stamp = editAt;
            long cell = editCell;
            long end = editEnd;
            localReview =
                    !reviewDue
                            && cursor == null
                            && !moved
                            && damage == reviewStamp + 1
                            && cell != Long.MIN_VALUE
                            && stamp == damage && editAt == damage
                            && obstructions == damage;
            if (localReview) bounds.set(cell, end, x, y, z);
            reviewStamp = damage;
            if (!view.active.isEmpty()) reviewDue = true;
        }
    }

    void appendTo(ArrayList<Hit> batch) {
        if (hide.isEmpty()) return;
        // 常见的单格重藏不必通过 addAll 再分配一个临时数组。
        for (int i = 0; i < hide.size(); i++) batch.add(hide.get(i));
        hide.clear();
    }

    // Finish a cursor even if the player keeps moving. One more pass then
    // covers the latest eye, including the prefix checked before that move.
    void resume(long start, long allowance, boolean solid, boolean movingOnly) {
        // 眼位准备计入预算。移动时新旧视线共用剩余时间，有近处开口时优先恢复新矿。
        long now = System.nanoTime();
        long remaining = allowance - (now - start);
        long limit = now + Math.max(0, remaining) / (movingOnly ? 2 : 3);
        if (cursor == null) {
            cursor = view.active.iterator();
            reviewDue = false;
            // A wall can close on several columns at once. Start with the ore
            // just seen through an opening, within the same review time slice.
            reviewedHit = lastOpeningHit;
            if (reviewedHit != Long.MIN_VALUE) {
                int x = BlockPos.getX(reviewedHit),
                        y = BlockPos.getY(reviewedHit),
                        z = BlockPos.getZ(reviewedHit);
                Tracked c = view.columns.get(key(x >> 4, z >> 4));
                if (c == null || !c.disclosed.contains(c.index(x, y, z)))
                    lastOpeningHit = reviewedHit = Long.MIN_VALUE;
                else {
                    reviewOne(c, c.index(x, y, z), x, y, z, solid);
                    if (System.nanoTime() >= limit) return;
                }
            }
        }
        do {
            if (members == null || !members.hasNext()) {
                members = null;
                current = null;
                if (!cursor.hasNext()) {
                    cursor = null;
                    return;
                }
                current = cursor.next();
                members = current.disclosed.iterator();
                if (!members.hasNext()) continue;
            }
            Tracked c = current;
            int i = members.nextInt();
            int x = c.blockX(i), y = c.blockY(i), z = c.blockZ(i);
            if (reviewedHit != Long.MIN_VALUE && BlockPos.asLong(x, y, z) == reviewedHit) continue;
            if (c.disclosed.contains(i)) reviewOne(c, i, x, y, z, solid);
        } while (System.nanoTime() < limit);
    }

    private void reviewOne(Tracked c, int i, int x, int y, int z, boolean solid) {
        if (localReview && !view.affected(x, y, z, bounds)) return;
        int id = c.get(i);
        if (id < 0 || view.mask[id] == 0) return;
        reviews.increment();
        gaps.clear();
        if (solid || view.sight.obstructed(x, y, z, gaps)) {
            // 保存本时间片内确实命中的实心格。它只是候选挡墙，不代表新眼位也被挡。
            Sight sight = view.sight;
            long wall = Publication.NO_WALL;
            if (!solid && sight.builtIn() && sight.blocker && gaps.isEmpty()) {
                wall = BlockPos.asLong(
                        (int) Math.floor(sight.ox + sight.bx),
                        (int) Math.floor(sight.oy + sight.by),
                        (int) Math.floor(sight.oz + sight.bz));
            }
            hide.add(new Hit(c, i, new BlockPos(x, y, z), id, true,
                    gaps.isEmpty() ? null : gaps.toLongArray(), wall));
        }
    }
}
