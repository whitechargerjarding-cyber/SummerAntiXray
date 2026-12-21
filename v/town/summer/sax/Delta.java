package town.summer.sax;

import static town.summer.sax.SummerAntiXray.*;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.*;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;

// A section packet modifies one column. Clone its sparse overlay once, not once per position.
final class Delta {
    private final View owner;
    private final SummerAntiXray plugin;
    private final int[] mask;

    Delta(View view, int[] mask) {
        this.owner = view;
        this.plugin = view.plugin;
        this.mask = mask;
    }

    Tracked col;
    Int2IntOpenHashMap edits;
    boolean dirty, border, removed, canBlock;
    long aperture = Long.MIN_VALUE;
    IntArrayList inserted;
    long edit = Long.MIN_VALUE;

    int cover(BlockPos p, int id) {
        if (col == null || mask[id] == 0) return mask[id];
        return Hosts.cover(
                Hosts.live.get(col.worldKey),
                col.index(p.getX(), p.getY(), p.getZ()),
                id,
                mask[id]);
    }

    BlockState change(BlockPos p, BlockState state) {
        int id = Block.getId(state), cover = mask[id];
        if (col == null) col = owner.columns.get(key(p.getX() >> 4, p.getZ() >> 4));
        if (col != null) {
            int i = col.index(p.getX(), p.getY(), p.getZ()), old = col.get(i);

            if (cover != 0 || old >= 0 && mask[old] != 0)
                col.records = Hosts.live.get(col.worldKey);
            if (old != id) {
                // Ordinary blocks bypass projection. Keep only differences relevant to visibility.
                if (old >= 0
                        && cover == 0
                        && mask[old] == 0
                        && plugin.shapes[old] == plugin.shapes[id]) {
                    changes.increment();
                    return state;
                }
                if ((i & 15) == 0
                        || (i & 15) == 15
                        || ((i >> 4) & 15) == 0
                        || ((i >> 4) & 15) == 15) border = true;
                // Removing occlusion cannot cut an existing line of sight.
                // Full -> full also leaves every other ore's sightline intact.
                if (old < 0
                        || plugin.shapes[old] != null
                                && plugin.shapes[id] != PASS
                                && plugin.shapes[old] != plugin.shapes[id]) canBlock = true;
                boolean toggle = cover != 0 && plugin.ores.same(old, id);
                if (!toggle) owner.revoke(col, i);
                edit = edits == null ? p.asLong() : Long.MIN_VALUE;
                if (edits == null)
                    edits = col.edits == null ? new Int2IntOpenHashMap() : col.edits.clone();
                int original = col.shared.column.state(i);
                if (original == id) edits.remove(i);
                else edits.put(i, id);
                if (original >= 0 && mask[original] == 0 && old >= 0) {
                    if (cover != 0 && mask[old] == 0) {
                        if (inserted == null) inserted = new IntArrayList(1);
                        inserted.add(i);
                    } else if (cover == 0 && mask[old] != 0) removed = true;
                }
                changes.increment();
                if (toggle)
                    return col.disclosed.contains(i) ? state : Block.stateById(cover(p, id));
                boolean target = old < 0 || cover != 0 || mask[old] != 0;
                // A closed path cannot become open by acquiring another full cube.
                // Still fence every in-flight publish in commit. For an opening,
                // a previously sealed neighbor may have had no ray at all.
                if (target
                        || plugin.shapes[id] != null
                                && (border
                                        || owner.pending != 0
                                        || (col.traversed & (1L << (i >>> 12))) != 0
                                        || col.nextToOre(i, mask))) {
                    aperture = dirty ? Long.MIN_VALUE : p.asLong();
                    dirty = true;
                    if (old >= 0
                            && plugin.shapes[id] != null
                            && plugin.shapes[old] != plugin.shapes[id]) owner.opening(p);
                }
            } else {
                same.increment();
                if (cover != 0 && col.disclosed.contains(i)) return state;
            }
        }
        return cover == 0 ? state : Block.stateById(cover(p, id));
    }

    void commit() {
        if (removed || inserted != null) {
            // A section update has distinct positions. Merge once per packet and
            // keep the previous array immutable for any running visibility pass.
            var list = inserted != null ? inserted : new IntArrayList(col.additions.length);
            for (int i : col.additions) {
                int state = edits.getOrDefault(i, -1);
                if (state >= 0 && mask[state] != 0) list.add(i);
            }
            // Local list has no writers after commit. Avoid a second array
            // for single insertions and exactly sized merges.
            int[] next =
                    list.isEmpty()
                            ? Column.EMPTY
                            : list.size() == list.elements().length
                                    ? list.elements()
                                    : list.toIntArray();
            if (inserted != null && next.length > 1) Arrays.sort(next);
            col.additions = next;
        }
        if (edits != null) col.edits = edits.isEmpty() ? null : edits;
        if (edits != null) col.border++;
        if (border) owner.adjacent(col.worldKey.x(), col.worldKey.z());
        if (edits != null) {
            // A stale successful hit is always rejected even for closing-only edits.
            if (canBlock) owner.invalidateSight(edit);
            owner.geometry++;
            if (dirty) {
                owner.prioritize(key(col.worldKey.x(), col.worldKey.z()));
                // Event loop is the sole writer. Publish position before its revision.
                if (aperture != Long.MIN_VALUE) {
                    owner.changedAt = Long.MIN_VALUE;
                    owner.changedCell = aperture;
                    owner.changedAt = owner.revision + 1;
                }
                owner.revision++;
            }
        }
    }
}
