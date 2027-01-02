package town.summer.sax;

import static town.summer.sax.ProjectionStats.rehides;
import static town.summer.sax.ProjectionStats.restored;
import static town.summer.sax.ProjectionStats.updates;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.*;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.Comparator;

/** Netty 串行处理。先准备本批状态，提交前核对可能被玩家调度器换掉的眼位。 */
final class Publication {
    // 过期批次只给少量关墙结果做常数次几何校验，大批次仍由玩家调度器复核。
    private static final int MAX_WALL_CHECKS = 8;
    private static final int SMALL_COLUMN_LIMIT = 8;
    // 小批次直接按段比较。密集更新才值得额外构造排序键和顺序数组。
    private static final int PACKED_SORT_MIN = 32;
    private static final int MAX_PACKED_COUNT = 1 << 16;
    static final long NO_WALL = Long.MIN_VALUE;

    record Hit(Tracked col, int index, BlockPos pos, int id, boolean hide, long[] gaps, long wall) {
        long section() {
            return SectionPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        }

        boolean blockedFrom(View.Eye eye) {
            if (!hide || wall == NO_WALL || gaps != null) return false;
            return RayKernel.shadows(
                    pos.getX() + .5 - eye.x(), pos.getY() + .5 - eye.y(), pos.getZ() + .5 - eye.z(),
                    BlockPos.getX(wall) + .5 - eye.x(), BlockPos.getY(wall) + .5 - eye.y(),
                    BlockPos.getZ(wall) + .5 - eye.z());
        }

        boolean attached(View view) {
            return view.columns.get(key(pos.getX() >> 4, pos.getZ() >> 4)) == col;
        }

        int current(View view) {
            // 未知地形按遮挡处理。仅当这一格依赖的缺列已到达时，撤回本次重藏并复核。
            if (gaps != null) {
                for (long column : gaps) {
                    if (view.columns.containsKey(column)) {
                        view.invalidateSight(Long.MIN_VALUE);
                        return -1;
                    }
                }
            }
            int state = col.get(index);
            return state >= 0 && view.mask[state] != 0 && view.plugin.ores.same(state, id) ? state : -1;
        }

        int output(View view, int state) {
            return hide ? Hosts.cover(col.records, index, state, view.mask[state]) : state;
        }
    }

    // 只有当前眼位仍能证明整格被挡的结果可以提前交付。把其余项留在后缀，供调用方重试。
    static int confirmedHides(Hit[] list, View.Eye eye) {
        if (eye == null || list.length > MAX_WALL_CHECKS) return 0;
        int confirmed = 0;
        for (int i = 0; i < list.length; i++) {
            Hit hit = list[i];
            if (!hit.blockedFrom(eye)) continue;
            list[i] = list[confirmed];
            list[confirmed++] = hit;
        }
        return confirmed;
    }

    // 一个区块段内保留原顺序。同列的段相邻，整批只为每列准备一份公开状态。
    private static final Comparator<Hit> BY_SECTION = Comparator.comparingLong(Hit::section);

    private static boolean valid(View view, View.Eye eye, Sight.Rule rule) {
        return view.latest == eye && !view.closed && view.plugin.rules.current() == rule;
    }

    // 大批次只排基本类型。低 16 位保留原序号，同段内仍按输入顺序处理。
    // 坐标相对首段，范围外回退到完整段坐标，不能截断后把不同段合到一起。
    private static Hit[] grouped(Hit[] hits, int count) {
        if (count >= PACKED_SORT_MIN && count <= MAX_PACKED_COUNT) {
            BlockPos base = hits[0].pos;
            long[] order = new long[count];
            for (int i = 0; i < count; i++) {
                BlockPos pos = hits[i].pos;
                int x = (pos.getX() >> 4) - (base.getX() >> 4);
                int y = (pos.getY() >> 4) - (base.getY() >> 4);
                int z = (pos.getZ() >> 4) - (base.getZ() >> 4);
                if (x != (short) x || y != (short) y || z != (short) z) {
                    Arrays.sort(hits, 0, count, BY_SECTION);
                    return hits;
                }
                order[i] = (long) x << 48 | (z & 0xffffL) << 32 | (y & 0xffffL) << 16 | i;
            }
            Arrays.sort(order);
            var result = new Hit[count];
            for (int i = 0; i < count; i++) result[i] = hits[(int) order[i] & 0xffff];
            return result;
        }
        Arrays.sort(hits, 0, count, BY_SECTION);
        return hits;
    }

    static void send(View view, Hit[] list, int count, View.Eye eye, Sight.Rule rule) {
        if (count == 1) {
            single(view, list[0], eye, rule);
            return;
        }

        list = grouped(list, count);
        // 只有实际变更的槽位引用本列最终快照。提交前调度器仍可读旧集合。
        var changes = new IntSet[count];
        var packets = new Packet<?>[count];
        int size = 0, shown = 0, hidden = 0;
        Hit watched = null;
        Tracked column = null;
        IntSet next = null;

        for (int from = 0; from < count; ) {
            long section = list[from].section();
            int end = from + 1;
            while (end < count && list[end].section() == section) end++;
            Hit first = null;
            BlockState firstState = null;
            Short2ObjectOpenHashMap<BlockState> states = null;
            do {
                int slot = from++;
                Hit hit = list[slot];
                // 一个连接只有当前事件循环能换列。同一列的后续矿位无需重复查表。
                if (column != hit.col) {
                    if (!hit.attached(view)) continue;
                    column = hit.col;
                    next = null;
                }
                int state = hit.current(view);
                if (state < 0) continue;
                if (next == null) {
                    IntSet current = column.disclosed;
                    if (current.contains(hit.index) != hit.hide) continue;
                    next = editable(current, count, end - slot);
                }
                if (hit.hide) {
                    if (!next.remove(hit.index)) continue;
                    hidden++;
                } else {
                    if (!next.add(hit.index)) continue;
                    shown++;
                }
                changes[slot] = next;
                BlockState output = Block.stateById(hit.output(view, state));
                if (first == null) {
                    first = hit;
                    firstState = output;
                } else {
                    if (states == null) {
                        states = new Short2ObjectOpenHashMap<>(end - slot + 1);
                        states.put(SectionPos.sectionRelativePos(first.pos), firstState);
                    }
                    states.put(SectionPos.sectionRelativePos(hit.pos), output);
                }
                BlockPos p = hit.pos;
                if (view.watch != null && view.watch.matches(p.getX(), p.getY(), p.getZ())) watched = hit;
            } while (from < end);
            if (first != null) {
                packets[size++] = states == null
                        ? new ClientboundBlockUpdatePacket(first.pos, firstState)
                        : new ClientboundSectionBlocksUpdatePacket(SectionPos.of(first.pos), states);
            }
        }

        if (size == 0 || !valid(view, eye, rule)) return;
        IntSet committed = null;
        long now = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            if (changes[i] == null) continue;
            Hit hit = list[i];
            if (changes[i].contains(hit.index) != hit.hide) remember(view, hit, now);
            if (committed != changes[i]) {
                committed = changes[i];
                view.replace(hit.col, committed);
            }
        }
        if (shown != 0) restored.add(shown);
        if (hidden != 0) rehides.add(hidden);
        if (watched != null) {
            int state = watched.col.get(watched.index);
            view.watch.block(watched.pos, state, watched.output(view, state), watched.hide ? "重新隐藏" : "恢复");
        }
        for (int i = 0; i < size; i++) view.ctx.write(packets[i]);
        updates.add(size);
        view.ctx.flush();
    }

    private static void remember(View view, Hit h, long now) {
        OreHistory history = view.history;
        if (history == null) return;
        history.commit(h.col.worldKey.dimension(), h.pos.getX(), h.pos.getY(), h.pos.getZ(),
                view.plugin.ores.kind[h.id], h.hide, now);
    }

    // 小集合是跨线程只读快照。按首段的改动量预分配，避免为两三格矿建立哈希表。
    private static IntSet editable(IntSet current, int count, int firstSection) {
        int capacity = current.size() + count;
        IntSet copy = capacity > SMALL_COLUMN_LIMIT
                ? new IntOpenHashSet(Math.max(firstSection, current.size()))
                : new IntArraySet(capacity);
        copy.addAll(current);
        return copy;
    }

    private static void single(View view, Hit h, View.Eye eye, Sight.Rule rule) {
        if (!h.attached(view)) return;
        int state = h.current(view);
        if (state < 0) return;
        IntSet current = h.col.disclosed;
        if (current.contains(h.index) != h.hide) return;
        IntSet next;
        if (current.isEmpty()) next = IntSets.singleton(h.index);
        else if (h.hide && current.size() == 1) next = IntSets.EMPTY_SET;
        else {
            next = editable(current, 1, 1);
            if (h.hide) next.remove(h.index);
            else next.add(h.index);
        }
        int output = h.output(view, state);
        var packet = new ClientboundBlockUpdatePacket(h.pos, Block.stateById(output));
        if (!valid(view, eye, rule)) return;
        remember(view, h, System.currentTimeMillis());
        view.replace(h.col, next);
        if (h.hide) rehides.increment();
        else restored.increment();
        if (view.watch != null) view.watch.block(h.pos, state, output, h.hide ? "重新隐藏" : "恢复");
        view.ctx.writeAndFlush(packet);
        updates.increment();
    }
}
