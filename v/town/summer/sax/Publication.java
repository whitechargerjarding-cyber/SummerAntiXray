package town.summer.sax;

import static town.summer.sax.ProjectionStats.rehides;
import static town.summer.sax.ProjectionStats.restored;
import static town.summer.sax.ProjectionStats.updates;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.*;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.Map;

/** Netty only. View checks the eye and revision before handing off a batch. */
final class Publication {
    record Hit(Tracked col, int index, BlockPos pos, int id, boolean hide) {}

    static void send(View view, Hit[] list) {
        Tracked batch = null;
        IntOpenHashSet copy = null;
        Map<SectionPos, Short2ObjectOpenHashMap<BlockState>> sections =
                list.length > 1 ? new HashMap<>() : null;
        for (var h : list) {
            var p = h.pos;
            int id = h.col.get(h.index);
            if (view.columns.get(key(p.getX() >> 4, p.getZ() >> 4)) != h.col
                    || id < 0
                    || view.mask[id] == 0
                    || !view.plugin.ores.same(id, h.id)) continue;
            // Single reveal into an empty column, or removal of its last
            // ore, needs no mutable hash table or packet grouping.
            if (sections == null && h.col.disclosed.size() == (h.hide ? 1 : 0)) {
                if (h.hide && !h.col.disclosed.contains(h.index)) return;
                view.replace(h.col, h.hide ? IntSets.EMPTY_SET : IntSets.singleton(h.index));
                if (h.hide) {
                    id = Hosts.cover(h.col.records, h.index, id, view.mask[id]);
                    rehides.increment();
                } else restored.increment();
                if (view.watch != null)
                    view.watch.block(p, h.col.get(h.index), id, h.hide ? "重新隐藏" : "恢复");
                view.ctx.writeAndFlush(new ClientboundBlockUpdatePacket(p, Block.stateById(id)));
                updates.increment();
                return;
            }
            if (batch != h.col) {
                if (batch != null) view.replace(batch, copy);
                batch = h.col;
                copy = new IntOpenHashSet(batch.disclosed);
            }
            if (h.hide) {
                if (!copy.remove(h.index)) continue;
                id = Hosts.cover(batch.records, h.index, id, view.mask[id]);
                rehides.increment();
            } else {
                if (!copy.add(h.index)) continue;
                restored.increment();
            }
            BlockState state = Block.stateById(id);
            if (view.watch != null)
                view.watch.block(p, h.col.get(h.index), id, h.hide ? "重新隐藏" : "恢复");
            if (sections == null) {
                view.ctx.write(new ClientboundBlockUpdatePacket(p, state));
                updates.increment();
            } else
                sections.computeIfAbsent(SectionPos.of(p), s -> new Short2ObjectOpenHashMap<>())
                        .put(SectionPos.sectionRelativePos(p), state);
        }
        if (batch == null) return;
        view.replace(batch, copy);
        if (sections != null)
            sections.forEach(
                    (section, states) -> {
                        view.ctx.write(new ClientboundSectionBlocksUpdatePacket(section, states));
                        updates.increment();
                    });
        view.ctx.flush();
    }
}
