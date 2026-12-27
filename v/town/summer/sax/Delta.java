package town.summer.sax;

import static town.summer.sax.ProjectionStats.changes;
import static town.summer.sax.ProjectionStats.same;
import static town.summer.sax.SummerAntiXray.PASS;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.*;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 一条单块或段更新只涉及一列。Netty 逐格确定发给玩家的状态，包结束时
 * 一次性提交稀疏变更。调度器仍可安全读取上一批的数组和集合。
 */
final class Delta {
    private static final long MULTIPLE = Long.MIN_VALUE;
    private final View owner;
    private final SummerAntiXray plugin;
    private final int[] mask;

    private Tracked col;
    private Int2IntOpenHashMap edits;
    private IntArrayList inserted;
    private IntSet remaining;
    private boolean removed, canBlock, dirty;
    private int sides, changedIndex;
    private long edit = MULTIPLE, aperture = MULTIPLE;

    private SectionPos section;
    private Short2ObjectOpenHashMap<BlockState> projected;
    private boolean hasPrefix;

    Delta(View owner, int[] mask) {
        this.owner = owner;
        this.plugin = owner.plugin;
        this.mask = mask;
    }

    ClientboundBlockUpdatePacket project(ClientboundBlockUpdatePacket packet) {
        var pos = packet.getPos();
        var state = packet.getBlockState();
        var sent = change(pos, state);
        commit();
        if (owner.watch != null)
            owner.watch.block(pos, Block.getId(state), Block.getId(sent), "单块");
        return sent == state ? packet : new ClientboundBlockUpdatePacket(pos, sent);
    }

    ClientboundSectionBlocksUpdatePacket project(ClientboundSectionBlocksUpdatePacket packet) {
        packet.runUpdates(this::collect);
        commit();
        if (projected == null) return packet;

        // 首个改写位置前的普通方块直接沿用原状态，无需再查矿位、宿主或公开集合。
        if (hasPrefix)
            packet.runUpdates((pos, state) ->
                    projected.putIfAbsent(SectionPos.sectionRelativePos(pos), state));
        return new ClientboundSectionBlocksUpdatePacket(section, projected);
    }

    private void collect(BlockPos pos, BlockState state) {
        var sent = change(pos, state);
        if (owner.watch != null)
            owner.watch.block(pos, Block.getId(state), Block.getId(sent), "段更新");
        if (projected == null) {
            if (sent == state) {
                hasPrefix = true;
                return;
            }
            section = SectionPos.of(pos);
            projected = new Short2ObjectOpenHashMap<>();
        }
        projected.put(SectionPos.sectionRelativePos(pos), sent);
    }

    BlockState change(BlockPos pos, BlockState state) {
        int id = Block.getId(state), cover = mask[id];
        if (col == null) col = owner.columns.get(key(pos.getX() >> 4, pos.getZ() >> 4));
        if (col == null) return cover == 0 ? state : Block.stateById(cover);

        int i = col.index(pos.getX(), pos.getY(), pos.getZ());
        int old = col.get(i);
        boolean ore = cover != 0 || (old >= 0 && mask[old] != 0);
        if (ore) col.records = Hosts.live.get(col.worldKey);
        if (old == id) {
            same.increment();
        } else {
            changes.increment();
            // 普通方块且遮挡形状相同，直接透传，不使可见性结果失效。
            if (!ore && old >= 0 && plugin.shapes[old] == plugin.shapes[id]) return state;
            record(pos, i, old, id);
            boolean toggle = cover != 0 && plugin.ores.same(old, id);
            if (!toggle) {
                revoke(i);
                if (old < 0 || ore || mayOpen(i, id)) wake(pos, old, id);
            }
        }
        if (cover == 0 || (remaining == null ? col.disclosed : remaining).contains(i)) return state;
        return Block.stateById(Hosts.cover(col.records, i, id, cover));
    }

    private void revoke(int i) {
        if (!col.disclosed.contains(i)) return;
        if (remaining == null)
            remaining = col.disclosed.size() == 1 ? IntSets.EMPTY_SET : new IntOpenHashSet(col.disclosed);
        if (!remaining.isEmpty()) remaining.remove(i);
    }

    private void record(BlockPos pos, int i, int old, int id) {
        if (edits == null) {
            edits = col.edits == null ? new Int2IntOpenHashMap() : col.edits.clone();
            changedIndex = i;
            edit = pos.asLong();
        } else {
            changedIndex = -1;
            edit = MULTIPLE;
        }
        int original = col.shared.column.state(i);
        if (original == id) edits.remove(i);
        else edits.put(i, id);

        sides |= OreSurface.sides(i);
        if (old < 0 || (plugin.shapes[old] != null && plugin.shapes[id] != PASS
                && plugin.shapes[old] != plugin.shapes[id])) canBlock = true;

        // 原列已有的矿位始终在基础索引中，新增索引只管理原先不是矿的位置。
        if (original < 0 || mask[original] != 0 || old < 0) return;
        if (mask[id] != 0 && mask[old] == 0) {
            if (inserted == null) inserted = new IntArrayList(1);
            inserted.add(i);
        } else if (mask[id] == 0 && mask[old] != 0) removed = true;
    }

    private boolean mayOpen(int i, int id) {
        // 尚未发射过射线的封闭矿物也可能被挖开，必须检查相邻六面。
        return plugin.shapes[id] != null
                && (OreSurface.sides(i) != 0 || owner.pending != 0
                        || (col.traversed & (1L << (i >>> 12))) != 0 || col.nextToOre(i, mask));
    }

    private void wake(BlockPos pos, int old, int id) {
        aperture = dirty ? MULTIPLE : pos.asLong();
        dirty = true;
        if (old >= 0 && plugin.shapes[id] != null && plugin.shapes[old] != plugin.shapes[id])
            owner.opening(pos);
    }

    private int[] additions() {
        var list = inserted != null ? inserted : new IntArrayList(col.additions.length);
        for (int i : col.additions) {
            int state = edits.getOrDefault(i, -1);
            if (state >= 0 && mask[state] != 0) list.add(i);
        }
        if (list.isEmpty()) return Column.EMPTY;
        int[] next = list.size() == list.elements().length ? list.elements() : list.toIntArray();
        if (inserted != null && next.length > 1) Arrays.sort(next);
        return next;
    }

    void commit() {
        if (edits == null) return;
        if (remaining != null) owner.replace(col, remaining);
        if (removed || inserted != null) col.additions = additions();
        col.edits = edits.isEmpty() ? null : edits;
        col.changed(changedIndex);
        int x = col.worldKey.x(), z = col.worldKey.z();
        if (sides != 0) owner.adjacent(x, z, sides);

        // 仅封闭的变化也要阻止旧射线结果发布，但无需启动新一轮找矿。
        if (canBlock) owner.invalidateSight(edit);
        owner.geometry++;
        if (!dirty) return;
        owner.prioritize(key(x, z));
        if (aperture != MULTIPLE) {
            owner.changedAt = MULTIPLE;
            owner.changedCell = aperture;
            owner.changedAt = owner.revision + 1;
        }
        owner.revision++;
    }
}
