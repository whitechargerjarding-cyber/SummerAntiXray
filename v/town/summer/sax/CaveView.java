package town.summer.sax;

import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** 连接的空气投影。读写区块与发包都由同一个事件循环排序，不调用世界 API。 */
final class CaveView {
    static final BitSet UNKNOWN = new BitSet();
    private static final int BELOW = 16;
    private static final int RADIUS = 2;
    private static final int KEEP_RADIUS = RADIUS + 1;

    static final class Layer {
        // 未收到光照资料和明确全暗必须区分。null 为全暗。
        BitSet sky = UNKNOWN, light = UNKNOWN, sent;
        long[] darkAir;
    }

    static final LongAdder checks = new LongAdder(), initial = new LongAdder(),
            reveals = new LongAdder(), hides = new LongAdder(), packets = new LongAdder(),
            passes = new LongAdder(), time = new LongAdder();
    private final View view;
    private final CaveMask proof;
    private final Set<Tracked> masked = new HashSet<>();
    private final Set<Tracked> lamps = new HashSet<>();
    private final EditBounds edits = new EditBounds();
    private int minX, minY, minZ, maxX, maxY, maxZ;
    private boolean local;
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean dirty;
    private volatile long lastCell = Long.MIN_VALUE;
    private View.Eye landing;

    CaveView(View view) {
        this.view = view;
        proof = new CaveMask(view);
    }

    private void changed() {
        local = false;
        dirty = true;
    }

    // 合并本轮编辑范围。灯光变化最多影响离光源十四格的目标。
    void changed(Tracked col, int low, int high, boolean lighting) {
        if (dirty && !local) return;
        int margin = lighting ? 15 : 0;
        int a = col.blockX(low) - margin, b = col.blockY(low) - margin, c = col.blockZ(low) - margin;
        int d = col.blockX(high) + margin, e = col.blockY(high) + margin, f = col.blockZ(high) + margin;
        var eye = view.latest;
        if (eye != null && (b > Math.max(BELOW, eye.y() + 5)
                || !within(col, cell(eye.x()), cell(eye.z()), KEEP_RADIUS + 1))) return;
        minX = dirty ? Math.min(minX, a) : a;
        minY = dirty ? Math.min(minY, b) : b;
        minZ = dirty ? Math.min(minZ, c) : c;
        maxX = dirty ? Math.max(maxX, d) : d;
        maxY = dirty ? Math.max(maxY, e) : e;
        maxZ = dirty ? Math.max(maxZ, f) : f;
        local = true;
        dirty = true;
    }

    void lamp(Tracked col, int index, int brightness) {
        if (brightness > 0) {
            if (col.lamps == null) col.lamps = new BitSet();
            col.lamps.set(index);
            lamps.add(col);
        } else if (col.lamps != null) {
            col.lamps.clear(index);
            if (col.lamps.isEmpty()) {
                lamps.remove(col);
                col.lamps = null;
            }
        }
    }

    void teleport(View.Eye destination) {
        // 在位置包出站前只撤销新落点不能继续证明的填充。相对传送没有可靠的绝对落点。
        landing = destination;
        if (destination != null && !dirty && lastCell == position(destination)) return;
        long start = System.nanoTime();
        if (destination != null)
            proof.begin(cell(destination.x()), cell(destination.y()), cell(destination.z()));
        for (var it = masked.iterator(); it.hasNext();) {
            Tracked col = it.next();
            boolean check = destination != null && within(col, cell(destination.x()), cell(destination.z()), KEEP_RADIUS);
            boolean any = false;
            for (int n = 0; n < col.caves.length; n++) {
                if (col.caves[n].sent == null) continue;
                BitSet keep = check ? recheck(col, n) : null;
                apply(col, n, keep);
                any |= keep != null;
            }
            if (!any) it.remove();
        }
        finish(start);
        changed();
    }

    // 只有刚才已经填充、且当前眼位仍有完整遮挡证明的格子才可保留。
    private BitSet recheck(Tracked col, int n) {
        BitSet keep = decide(col, n);
        if (keep == null) return null;
        keep.and(col.caves[n].sent);
        return keep.isEmpty() ? null : keep;
    }

    void forget(Tracked old) {
        masked.remove(old);
        if (lamps.remove(old)) changed();
        else changed(old, 0, view.sectionCount * 4096 - 1, false);
    }

    private static int cell(double value) {
        return (int) Math.floor(value);
    }

    private static boolean within(Tracked col, int x, int z, int radius) {
        return Math.abs((x >> 4) - col.worldKey.x()) <= radius
                && Math.abs((z >> 4) - col.worldKey.z()) <= radius;
    }

    BitSet[] install(Tracked col, ClientboundLevelChunkWithLightPacket packet)
            throws ReflectiveOperationException {
        int count = Math.min(view.sectionCount, (BELOW - view.low) >> 4);
        if (count <= 0) return null;
        Layer[] layers = new Layer[count];
        for (int i = 0; i < count; i++) layers[i] = new Layer();
        view.plugin.cavePackets.initial(layers, packet);
        col.caves = layers;
        View.Eye eye = view.latest;
        if (eye == null) eye = landing;
        if (eye == null || !within(col, cell(eye.x()), cell(eye.z()), RADIUS)) return null;
        changed(col, 0, view.sectionCount * 4096 - 1, false);

        long started = System.nanoTime();
        proof.begin(cell(eye.x()), cell(eye.y()), cell(eye.z()));
        BitSet[] result = null;
        for (int n = 0; n < count; n++) {
            BitSet fill = decide(col, n);
            if (fill == null) continue;
            if (result == null) result = new BitSet[count];
            result[n] = layers[n].sent = fill;
            initial.add(fill.cardinality());
        }
        if (result != null) masked.add(col);
        finish(started);
        return result;
    }

    private BitSet decide(Tracked col, int n) {
        Layer layer = col.caves[n];
        if (layer.sky == UNKNOWN || layer.light == UNKNOWN) return null;
        BitSet fill = proof.compute(col, n, layer);
        if (fill == null || lamps.isEmpty()) return fill;
        // 核心可能仅发送发光方块，由客户端计算局部光照。即使没有独立光照包也留出照明范围。
        int y = col.blockY(n << 12);
        for (Tracked source : lamps) {
            if (Math.abs(source.worldKey.x() - col.worldKey.x()) > 1
                    || Math.abs(source.worldKey.z() - col.worldKey.z()) > 1) continue;
            int count = 0;
            int lo = Math.max(0, n - 1) << 12;
            for (int i = source.lamps.nextSetBit(lo); i >= 0 && i < (n + 2) << 12;
                    i = source.lamps.nextSetBit(i + 1)) {
                if (++count > 16) return null;
                int level = Block.stateById(source.get(i)).getLightEmission();
                int dx = source.blockX(i) - col.blockX(0), dz = source.blockZ(i) - col.blockZ(0);
                int dy = source.blockY(i) - y;
                for (int j = fill.nextSetBit(0); j >= 0; j = fill.nextSetBit(j + 1)) {
                    if (Math.abs(dx - (j & 15)) + Math.abs(dy - (j >> 8)) + Math.abs(dz - (j >> 4 & 15)) < level)
                        fill.clear(j);
                }
                if (fill.isEmpty()) return null;
            }
        }
        return fill;
    }

    private void finish(long started) {
        proof.end();
        checks.add(proof.planes);
        proof.planes = 0;
        time.add(System.nanoTime() - started);
    }

    boolean hidden(Tracked col, int index) {
        int n = index >>> 12;
        if (col.caves == null || n >= col.caves.length) return false;
        BitSet bits = col.caves[n].sent;
        return bits != null && bits.get(index & 4095);
    }

    BlockState update(Tracked col, int index, BlockState state) {
        if (CaveMask.air(Block.getId(state)))
            return Block.stateById(CaveMask.filler(col.blockY(index)));
        // 这次普通更新本身就覆盖了填充，不再发一次旧空气。
        col.caves[index >>> 12].sent.clear(index & 4095);
        return state;
    }

    // 段包先提交全部编辑，再判断新空气，不能用同一批刚挖掉的墙作证。
    BitSet added(Tracked col, int n, BitSet added) {
        var eye = view.latest;
        if (eye == null || n >= col.caves.length || !within(col, cell(eye.x()), cell(eye.z()), RADIUS)) return null;
        long start = System.nanoTime();
        proof.begin(cell(eye.x()), cell(eye.y()), cell(eye.z()));
        BitSet fill = decide(col, n);
        finish(start);
        if (fill == null) return null;
        fill.and(added);
        if (fill.isEmpty()) return null;
        Layer layer = col.caves[n];
        if (layer.sent == null) layer.sent = fill;
        else layer.sent.or(fill);
        masked.add(col);
        hides.add(fill.cardinality());
        return fill;
    }

    void schedule(View.Eye eye) {
        if (eye == null || (!dirty && lastCell == position(eye)) || !queued.compareAndSet(false, true)) return;
        view.ctx.executor().execute(() -> {
            try {
                if (view.closed || view.caves != this || view.latest == null) return;
                refresh(view.latest);
            } catch (RuntimeException error) {
                ProjectionStats.errors.increment();
                view.plugin.owner.getLogger().log(java.util.logging.Level.SEVERE, "洞穴投影无法同步，断开当前连接", error);
                view.ctx.close();
            } finally {
                queued.set(false);
            }
        });
    }

    private static long position(View.Eye eye) {
        return net.minecraft.core.BlockPos.asLong(cell(eye.x()), cell(eye.y()), cell(eye.z()));
    }

    private void refresh(View.Eye eye) {
        boolean limited = local && lastCell == position(eye);
        // 遮挡证明涵盖眼位格外四格，墙角变化也必须能触发复核。
        if (limited) edits.set(net.minecraft.core.BlockPos.asLong(minX - 5, minY - 5, minZ - 5),
                net.minecraft.core.BlockPos.asLong(maxX + 5, maxY + 5, maxZ + 5), eye.x(), eye.y(), eye.z());
        local = false;
        dirty = false;
        lastCell = position(eye);
        landing = null;
        long start = System.nanoTime();
        passes.increment();
        int x = cell(eye.x()), z = cell(eye.z());
        proof.begin(x, cell(eye.y()), z);
        boolean wrote = false;
        for (var it = masked.iterator(); it.hasNext();) {
            Tracked old = it.next();
            if (within(old, x, z, RADIUS)) continue;
            // 跨区块时只复核外圈已有填充，不因跨过一条边界就整列撤销。
            boolean fringe = within(old, x, z, KEEP_RADIUS);
            boolean any = false;
            for (int n = 0; n < old.caves.length; n++) {
                if (old.caves[n].sent == null) continue;
                if (fringe && limited && !affected(old, n, eye)) {
                    any = true;
                    continue;
                }
                BitSet next = fringe ? recheck(old, n) : null;
                wrote |= apply(old, n, next);
                any |= next != null;
            }
            if (!any) it.remove();
        }
        for (int dx = -RADIUS; dx <= RADIUS; dx++) {
            for (int dz = -RADIUS; dz <= RADIUS; dz++) {
                Tracked col = view.columns.get(View.key((x >> 4) + dx, (z >> 4) + dz));
                if (col == null || col.caves == null) continue;
                boolean any = false;
                for (int n = 0; n < col.caves.length; n++) {
                    if (limited && !affected(col, n, eye)) {
                        any |= col.caves[n].sent != null;
                        continue;
                    }
                    BitSet next = decide(col, n);
                    wrote |= apply(col, n, next);
                    any |= next != null;
                }
                if (any) masked.add(col);
                else masked.remove(col);
            }
        }
        if (wrote) view.ctx.flush();
        finish(start);
    }

    private boolean affected(Tracked col, int section, View.Eye eye) {
        return edits.section(col.blockX(0) + 8 - eye.x(), col.blockY(section << 12) + 8 - eye.y(),
                col.blockZ(0) + 8 - eye.z());
    }

    static short offset(int i) {
        return (short) ((i & 15) << 8 | (i & 240) | i >>> 8);
    }

    private boolean apply(Tracked col, int n, BitSet next) {
        Layer layer = col.caves[n];
        BitSet old = layer.sent;
        if (old == next || (old != null && old.equals(next))) return false;
        layer.sent = next;
        // 旧集合只由本连接持有，直接复用为差集。恢复必须读取此刻的真实状态。
        BitSet diff = old == null ? next : old;
        if (old != null && next != null) diff.xor(next);
        if (diff.isEmpty()) return false;
        var states = new Short2ObjectOpenHashMap<BlockState>(diff.cardinality());
        int restored = 0;
        int y = col.blockY(n << 12);
        for (int i = diff.nextSetBit(0); i >= 0; i = diff.nextSetBit(i + 1)) {
            int id = col.get(n << 12 | i);
            if (!CaveMask.air(id)) throw new IllegalStateException("stale cave air");
            if (next != null && next.get(i)) id = CaveMask.filler(y);
            else restored++;
            states.put(offset(i), Block.stateById(id));
            if (view.watch != null) {
                int index = n << 12 | i;
                var pos = new net.minecraft.core.BlockPos(col.blockX(index), col.blockY(index), col.blockZ(index));
                view.watch.block(pos, col.get(index), id, "洞穴更新");
            }
        }
        var section = SectionPos.of(col.worldKey.x(), y >> 4, col.worldKey.z());
        view.ctx.write(new ClientboundSectionBlocksUpdatePacket(section, states));
        reveals.add(restored);
        hides.add(states.size() - restored);
        packets.increment();
        return true;
    }
}
