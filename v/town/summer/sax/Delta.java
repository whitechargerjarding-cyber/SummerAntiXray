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
    private Int2IntOpenHashMap[] edits;
    private Int2IntOpenHashMap layer;
    private int height;
    private IntArrayList inserted;
    private IntSet remaining;
    private boolean removed, canBlock, dirty;
    private int sides, lowIndex, highIndex;

    private SectionPos section;
    private Short2ObjectOpenHashMap<BlockState> projected;
    private boolean hasPrefix, lighting, affectsCaves;
    private java.util.BitSet newAir;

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
        if (newAir != null && owner.caves.added(col, height, newAir) != null)
            sent = Block.stateById(CaveMask.filler(pos.getY()));
        if (owner.watch != null)
            owner.watch.block(pos, Block.getId(state), Block.getId(sent), "单块");
        return sent == state ? packet : new ClientboundBlockUpdatePacket(pos, sent);
    }

    ClientboundSectionBlocksUpdatePacket project(ClientboundSectionBlocksUpdatePacket packet) {
        packet.runUpdates(this::collect);
        commit();
        if (newAir != null) {
            var fill = owner.caves.added(col, height, newAir);
            if (fill != null) {
                int y = col.blockY(height << 12);
                if (projected == null) {
                    section = SectionPos.of(col.worldKey.x(), y >> 4, col.worldKey.z());
                    projected = new Short2ObjectOpenHashMap<>();
                }
                var rock = Block.stateById(CaveMask.filler(y));
                for (int j = fill.nextSetBit(0); j >= 0; j = fill.nextSetBit(j + 1)) {
                    projected.put(CaveView.offset(j), rock);
                }
            }
        }
        if (owner.watch != null) {
            packet.runUpdates((pos, state) -> {
                var sent = projected == null ? state : projected.getOrDefault(SectionPos.sectionRelativePos(pos), state);
                owner.watch.block(pos, Block.getId(state), Block.getId(sent), "段更新");
            });
        }
        if (projected == null) return packet;

        // 首个改写位置前的普通方块直接沿用原状态，无需再查矿位、宿主或公开集合。
        if (hasPrefix)
            packet.runUpdates((pos, state) ->
                    projected.putIfAbsent(SectionPos.sectionRelativePos(pos), state));
        return new ClientboundSectionBlocksUpdatePacket(section, projected);
    }

    private void collect(BlockPos pos, BlockState state) {
        var sent = change(pos, state);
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
        if (old < 0) return cover == 0 ? state : Block.stateById(cover);
        boolean ore = cover != 0 || mask[old] != 0;
        if (ore) col.records = Hosts.live.get(col.worldKey);
        if (old == id) {
            same.increment();
        } else {
            changes.increment();
            // 普通方块且遮挡形状相同，直接透传，不使可见性结果失效。
            boolean track = owner.caves != null && col.caves != null;
            boolean lamp = track && pos.getY() < 31 && Block.stateById(old).getLightEmission() != state.getLightEmission();
            boolean caveChange = track && (lamp || CaveMask.rock(old) != CaveMask.rock(id)
                    || (pos.getY() < 16 && (CaveMask.air(old) || CaveMask.air(id))));
            if (!ore && !caveChange && plugin.shapes[old] == plugin.shapes[id]) return state;
            if (caveChange) {
                affectsCaves = true;
                if (lamp) {
                    lighting = true;
                    owner.caves.lamp(col, i, state.getLightEmission());
                }
                if (CaveMask.air(id) && !CaveMask.air(old) && i >>> 12 < col.caves.length) {
                    if (newAir == null) newAir = new java.util.BitSet();
                    newAir.set(i & 4095);
                }
            }
            record(i, old, id);
            boolean toggle = cover != 0 && plugin.ores.same(old, id);
            if (!toggle) {
                revoke(i);
                if (ore || mayOpen(i, id)) wake(pos, old, id);
            }
        }
        if (owner.caves != null && owner.caves.hidden(col, i))
            state = owner.caves.update(col, i, state);
        if (cover == 0 || (remaining == null ? col.disclosed : remaining).contains(i)) return state;
        return Block.stateById(Hosts.cover(col.records, i, id, cover));
    }

    private void revoke(int i) {
        if (!col.disclosed.contains(i)) return;
        if (remaining == null)
            remaining = col.disclosed.size() == 1 ? IntSets.EMPTY_SET : new IntOpenHashSet(col.disclosed);
        if (!remaining.isEmpty()) remaining.remove(i);
    }

    private void record(int i, int old, int id) {
        if (edits == null) {
            var current = col.edits;
            height = i >>> 12;
            edits = current == null ? new Int2IntOpenHashMap[height + 1]
                    : Arrays.copyOf(current, Math.max(current.length, height + 1));
            layer = edits[height] == null ? new Int2IntOpenHashMap(4) : edits[height].clone();
            edits[height] = layer;
            lowIndex = highIndex = i;
        } else {
            // 沿用 Tracked.index 的 Y/Z/X 布局。分别比较三个轴，两个角不必是实际改动格。
            lowIndex = Math.min(lowIndex & ~0xff, i & ~0xff)
                    | Math.min(lowIndex & 0xf0, i & 0xf0) | Math.min(lowIndex & 15, i & 15);
            highIndex = Math.max(highIndex & ~0xff, i & ~0xff)
                    | Math.max(highIndex & 0xf0, i & 0xf0) | Math.max(highIndex & 15, i & 15);
        }
        int original = col.shared.column.state(i);
        if (original == id) layer.remove(i);
        else layer.put(i, id);

        sides |= OreSurface.sides(i);
        if (plugin.shapes[old] != null && plugin.shapes[id] != PASS
                && plugin.shapes[old] != plugin.shapes[id]) canBlock = true;

        // 原列已有的矿位始终在基础索引中，新增索引只管理原先不是矿的位置。
        if (mask[original] != 0) return;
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
        dirty = true;
        if (plugin.shapes[id] != null && plugin.shapes[old] != plugin.shapes[id])
            owner.opening(pos);
    }

    private int[] additions() {
        var list = inserted != null ? inserted : new IntArrayList(col.additions.length);
        for (int i : col.additions) {
            if (i >>> 12 != height || mask[col.shared.column.state(i, edits)] != 0) list.add(i);
        }
        if (list.isEmpty()) return Column.EMPTY;
        int[] next = list.size() == list.elements().length ? list.elements() : list.toIntArray();
        if (inserted != null && next.length > 1) Arrays.sort(next);
        return next;
    }

    private long position(int index) {
        return BlockPos.asLong(col.blockX(index), col.blockY(index), col.blockZ(index));
    }

    void commit() {
        if (edits == null) return;
        if (remaining != null) owner.replace(col, remaining);
        if (removed || inserted != null) col.additions = additions();
        if (layer.isEmpty()) {
            edits[height] = null;
            boolean empty = true;
            for (var other : edits) {
                if (other != null) {
                    empty = false;
                    break;
                }
            }
            if (empty) edits = null;
        }
        col.edits = edits;
        if (affectsCaves) {
            if (height < col.caves.length) col.caves[height].darkAir = null;
            if (col.caveWalls != null) col.caveWalls[height] = null;
            owner.caves.changed(col, lowIndex, highIndex, lighting);
        }
        boolean single = lowIndex == highIndex;
        col.changed(single ? lowIndex : -1);
        int x = col.worldKey.x(), z = col.worldKey.z();
        if (sides != 0) owner.adjacent(x, z, sides);

        // 仅封闭的变化也要阻止旧射线结果发布，但无需启动新一轮找矿。
        long low = position(lowIndex);
        long high = single ? low : position(highIndex);
        if (canBlock) owner.invalidateSight(low, high);
        owner.geometry++;
        if (!dirty) return;
        owner.prioritize(key(x, z));
        owner.changedAt = MULTIPLE;
        owner.changedCell = low;
        owner.changedEnd = high;
        owner.changedAt = owner.revision + 1;
        owner.revision++;
    }
}
