package town.summer.sax;

import static town.summer.sax.SummerAntiXray.reviews;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.IntIterator;

import net.minecraft.core.BlockPos;

import town.summer.sax.Publication.Hit;

import java.util.ArrayList;
import java.util.Iterator;

/** The event loop only invalidates. The entity scheduler owns the cursor and pending hides. */
final class VisibilityReview {
    private final View view;
    private final ArrayList<Hit> hide = new ArrayList<>();
    private Iterator<Tracked> cursor;
    private IntIterator members;
    private Tracked current;
    private long reviewStamp;
    // Event loop writes the coordinate before the counter. If several
    // obstructions coalesce, the review must cover the whole public set.
    private volatile long editAt = -1, editCell, obstructions;

    void invalidate(long cell) {
        editAt = -1;
        editCell = cell;
        editAt = obstructions + 1;
        obstructions++;
    }

    private boolean localReview;
    private double rx, ry, rz;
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
            // Only a single edit and an unchanged eye can certify an unaffected ray.
            long cell = editCell;
            localReview =
                    !reviewDue
                            && cursor == null
                            && !moved
                            && damage == reviewStamp + 1
                            && cell != Long.MIN_VALUE
                            && editAt == damage
                            && obstructions == damage;
            if (localReview) {
                rx = BlockPos.getX(cell) + .5 - x;
                ry = BlockPos.getY(cell) + .5 - y;
                rz = BlockPos.getZ(cell) + .5 - z;
            }
            reviewStamp = damage;
            if (!view.active.isEmpty()) reviewDue = true;
        }
    }

    void appendTo(ArrayList<Hit> batch) {
        if (hide.isEmpty()) return;
        batch.addAll(hide);
        hide.clear();
    }

    // Finish a cursor even if the player keeps moving. One more pass then
    // covers the latest eye, including the prefix checked before that move.
    void resume(long start, long allowance, boolean solid) {
        long limit = start + allowance / 3;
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
            int x = c.worldKey.x() * 16 + (i & 15),
                    z = c.worldKey.z() * 16 + ((i >> 4) & 15),
                    y = c.shared.column.minimum + (i >> 8);
            if (reviewedHit != Long.MIN_VALUE && BlockPos.asLong(x, y, z) == reviewedHit) continue;
            if (c.disclosed.contains(i)) reviewOne(c, i, x, y, z, solid);
        } while (System.nanoTime() < limit);
    }

    private void reviewOne(Tracked c, int i, int x, int y, int z, boolean solid) {
        if (localReview && !view.affected(x, y, z, rx, ry, rz)) return;
        int id = c.get(i);
        if (id < 0 || view.mask[id] == 0) return;
        reviews.increment();
        if (solid || view.sight.sealed(x, y, z) || !view.sight.visible(x, y, z))
            hide.add(new Hit(c, i, new BlockPos(x, y, z), id, true));
    }
}
