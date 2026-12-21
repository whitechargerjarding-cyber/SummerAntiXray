package town.summer.sax;

import static town.summer.sax.SummerAntiXray.openingChecks;
import static town.summer.sax.SummerAntiXray.openingHits;
import static town.summer.sax.View.key;

import net.minecraft.core.BlockPos;

import java.util.Arrays;

/** Scheduler-owned cursor. Keep only coordinates across grants, never a visibility decision. */
final class OpeningSearch {
    private static final int BANDS = 8;
    private static final int CANDIDATES = 128;
    private long hole = Long.MIN_VALUE;
    private int openingBand, openingLeft;
    private double openingBest;
    private long openingTarget;

    boolean pending() {
        return hole != Long.MIN_VALUE;
    }

    void clear() {
        hole = Long.MIN_VALUE;
    }

    void start(long position) {
        hole = position;
        openingBand = 1;
        openingLeft = CANDIDATES;
        openingBest = 0;
        openingTarget = Long.MIN_VALUE;
    }

    // At high chunk arrival rates a newly loaded ore may never have been traced.
    // Sample at most eight loaded columns through a nearby opening, using only their
    // sparse position lists. Rank one candidate. Normal tracing and publication still apply.
    boolean resume(View view, long start, long allowance) {
        double ox = view.ox, oy = view.oy, oz = view.oz;
        double a = BlockPos.getX(hole) + .5 - ox,
                b = BlockPos.getY(hole) + .5 - oy,
                d = BlockPos.getZ(hole) + .5 - oz;
        double step = Math.max(Math.abs(a), Math.abs(d));
        if (step < .5 || step > 12) return true;
        // An opening intersecting eye height also admits horizontal rays.
        if (Math.abs(b) < .5) b = 0;
        search:
        while (openingBand <= BANDS) {
            if (System.nanoTime() - start >= allowance) return false;
            int n = openingBand++;
            double f = 16 * n / step;
            int cx = (int) Math.floor(ox + a * f) >> 4, cz = (int) Math.floor(oz + d * f) >> 4;
            Tracked col = view.columns.get(key(cx, cz));
            if (col == null) break;
            // Column.encode appends in increasing local-index (hence height) order.
            // Skip unrelated depth bands without exhausting the candidate quota.
            Column base = col.shared.column;
            double height = oy + b * f - base.minimum, radius = 16 + f * .5;
            int low = (int) Math.floor(height - radius) << 8;
            int high = (int) Math.ceil(height + radius) << 8;
            // Do not build or validate an entire surface just to inspect a narrow
            // height band. Merge sparse additions here if the surface is cold.
            var edits = col.edits;
            boolean ready = col.validated == col.border;
            boolean merged = edits != null && col.indexed == edits;
            int[] active = ready ? col.exposed : merged ? col.surface : base.ores;
            int[] extra = ready || merged ? Column.EMPTY : col.additions;
            for (int pass = extra.length == 0 ? 1 : 0; pass < 2; pass++) {
                int[] band = pass == 0 ? extra : active;
                int j = Arrays.binarySearch(band, low);
                for (j = j < 0 ? ~j : j; j < band.length && band[j] < high; j++) {
                    if (--openingLeft < 0) break search;
                    int i = band[j];
                    if (col.disclosed.contains(i)
                            || edits != null && view.mask[col.read(i, edits)] == 0) continue;
                    double y = base.minimum + (i >> 8) + .5 - oy;
                    double x = (cx << 4) + (i & 15) + .5 - ox,
                            z = (cz << 4) + ((i >> 4) & 15) + .5 - oz;
                    double dot = x * a + y * b + z * d;
                    if (dot <= 0) continue;
                    double alignment = dot * dot / (x * x + y * y + z * z);
                    if (alignment <= openingBest) continue;
                    openingBest = alignment;
                    openingTarget =
                            BlockPos.asLong(
                                    (cx << 4) + (i & 15),
                                    base.minimum + (i >> 8),
                                    (cz << 4) + ((i >> 4) & 15));
                    // A target centered on a horizontal opening at eye height
                    // deserves the first exact test. This is never a disclosure.
                    if (b == 0 && Math.abs(y) < .5 && Math.abs(x * d - z * a) < 1e-7) break search;
                }
            }
        }
        openingBand = BANDS + 1; // Ranking finished, even if this grant cannot afford the ray.
        if (openingTarget != Long.MIN_VALUE) {
            if (System.nanoTime() - start >= allowance) return false;
            int x = BlockPos.getX(openingTarget),
                    y = BlockPos.getY(openingTarget),
                    z = BlockPos.getZ(openingTarget);
            Tracked chosen = view.columns.get(key(x >> 4, z >> 4));
            if (chosen == null) return true;
            openingChecks.increment();
            view.check(chosen, chosen.index(x, y, z), null);
            if (view.hasReveals()) openingHits.increment();
        }
        return true;
    }

    // Look immediately behind an opened wall before materializing a cold
    // surface. This is just an ordering hint: view.check() still tests the live
    // target, all six neighbors and the full visibility rule on this grant.
    void checkNear(View view) {
        int x = BlockPos.getX(hole), y = BlockPos.getY(hole), z = BlockPos.getZ(hole);
        double dx = x + .5 - view.ox, dy = y + .5 - view.oy, dz = z + .5 - view.oz;
        double m = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        if (m < .5 || m > 8) return;
        int a = Math.abs(dx) == m ? (dx < 0 ? -1 : 1) : 0;
        int b = a == 0 && Math.abs(dy) == m ? (dy < 0 ? -1 : 1) : 0;
        int c = a == 0 && b == 0 ? (dz < 0 ? -1 : 1) : 0;
        for (int i = 1; i <= 4; i++) {
            x += a;
            y += b;
            z += c;
            int id = view.sight.get(x, y, z);
            if (id < 0) return;
            if (view.mask[id] != 0) {
                view.check(view.sight.cached, view.sight.cached.index(x, y, z), null);
                return;
            }
            if (view.plugin.shapes[id] == null) return;
        }
    }
}
