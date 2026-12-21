package town.summer.sax;

import static town.summer.sax.SummerAntiXray.*;
import static town.summer.sax.View.distance;
import static town.summer.sax.View.key;

import it.unimi.dsi.fastutil.ints.*;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;

import net.minecraft.core.*;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.*;
import java.util.*;

/** Stateless packet projection, called only by the owning Netty event loop. */
final class Projection {
    private static final Class<ClientboundLevelChunkPacketData> DATA =
            ClientboundLevelChunkPacketData.class;
    private static final Field RAW, ENTITIES;
    private static final Constructor<ClientboundLevelChunkPacketData> COPY;

    static {
        try {
            RAW = DATA.getDeclaredField("buffer");
            ENTITIES = DATA.getDeclaredField("blockEntitiesData");
            COPY = DATA.getDeclaredConstructor(Map.class, byte[].class, List.class);
            RAW.setAccessible(true);
            ENTITIES.setAccessible(true);
            COPY.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static void checkCodec() {
        if (RAW.getType() != byte[].class || !List.class.isAssignableFrom(ENTITIES.getType()))
            throw new IllegalStateException("区块数据字段 buffer 或 blockEntitiesData 类型不匹配");
    }

    @SuppressWarnings("unchecked")
    static Object map(View owner, Object msg) throws Exception {
        // Determine scope from each outbound spawn, including dimension changes in bundles.
        if (!owner.protecting
                && !owner.dimension.isEmpty()
                && !(msg instanceof ClientboundLoginPacket)
                && !(msg instanceof ClientboundRespawnPacket)
                && !(msg instanceof ClientboundBundlePacket)) return msg;
        if (msg instanceof ClientboundLevelChunkWithLightPacket p) {
            if (owner.dimension.isEmpty()) throw new IllegalStateException("chunk before login");
            long start = System.nanoTime();
            var data = p.chunkData();
            byte[] raw = (byte[]) RAW.get(data);
            var k = new Key(owner.dimension, p.x(), p.z());
            var ref = owner.plugin.acquire(k, raw, owner.low, owner.sectionCount);
            var next = new Tracked(k, ref);
            var old = owner.columns.put(key(p.x(), p.z()), next);
            owner.adjacent(p.x(), p.z());
            byte[] payload = ref.column.masked;
            if (old != null) {
                owner.active.remove(old);
                var eye = owner.latest;
                if (eye != null
                        && !old.disclosed.isEmpty()
                        && old.shared.column.minimum == ref.column.minimum) {
                    var proof = new Sight(owner, false);
                    proof.begin(eye);
                    var known = new IntOpenHashSet();
                    for (var it = old.disclosed.iterator(); it.hasNext(); ) {
                        int i = it.nextInt(), id = ref.column.state(i);
                        if (id < 0
                                || owner.mask[id] == 0
                                || !owner.plugin.ores.same(old.get(i), id)) continue;
                        int x = p.x() * 16 + (i & 15),
                                y = ref.column.minimum + (i >> 8),
                                z = p.z() * 16 + ((i >> 4) & 15);
                        if (!proof.sealed(x, y, z) && proof.visible(x, y, z)) known.add(i);
                    }
                    stateReads.add(proof.reads);
                    rays.add(proof.rayCount);
                    if (!known.isEmpty() && eye == owner.latest) {
                        owner.replace(next, known);
                        retained.add(known.size());
                        payload = ref.column.withVisible(owner.mask, known);
                    }
                }
                owner.plugin.release(old.worldKey, old.shared);
            }
            // Missing columns block rays, so a first arrival wakes the sweep
            // without invalidating a successful trace through known columns.
            long arrived = key(p.x(), p.z());
            if (distance(arrived, owner.eyeColumn) <= 1) owner.prioritize(arrived);
            if (old == null) owner.arrivals++;
            else {
                owner.invalidateSight(Long.MIN_VALUE);
                owner.revision++;
            }
            var entities = (List<?>) ENTITIES.get(data);
            var safe = Motion.entities(entities, owner.plugin.ores, k);
            if (ref.column.raw != payload || safe != entities) {
                var replacement = COPY.newInstance(data.getHeightmaps(), payload, safe);
                msg =
                        new ClientboundLevelChunkWithLightPacket(
                                p.x(), p.z(), replacement, p.lightData());
                projected.increment();
            }
            long ns = System.nanoTime() - start;
            decodeNs.add(ns);
            peakDecode.accumulate(ns);
            if (ns > 1_000_000) slow.increment();
        } else if (msg instanceof ClientboundBlockUpdatePacket p) {
            Delta delta = new Delta(owner, owner.mask);
            BlockState s = delta.change(p.getPos(), p.getBlockState());
            delta.commit();
            if (s != p.getBlockState()) return new ClientboundBlockUpdatePacket(p.getPos(), s);
        } else if (msg instanceof ClientboundSectionBlocksUpdatePacket p) {
            Delta delta = new Delta(owner, owner.mask);
            SectionPos[] sec = {null};
            boolean[] altered = {false};
            p.runUpdates(
                    (pos, s) -> {
                        if (sec[0] == null) sec[0] = SectionPos.of(pos);
                        BlockState to = delta.change(pos, s);
                        if (to != s) altered[0] = true;
                    });
            delta.commit();
            if (altered[0]) {
                var all = new Short2ObjectOpenHashMap<BlockState>();
                p.runUpdates(
                        (pos, state) -> {
                            int cover = delta.cover(pos, Block.getId(state));
                            boolean open =
                                    delta.col != null
                                            && delta.col.disclosed.contains(
                                                    delta.col.index(
                                                            pos.getX(), pos.getY(), pos.getZ()));
                            all.put(
                                    SectionPos.sectionRelativePos(pos),
                                    cover == 0 || open ? state : Block.stateById(cover));
                        });
                return new ClientboundSectionBlocksUpdatePacket(sec[0], all);
            }
        } else if (msg instanceof ClientboundLevelEventPacket p && p.getType() == 2001) {
            int id = p.getData();
            int cover = effectCover(owner, p.getPos(), id);
            if (cover != 0) {
                effects.increment();
                return new ClientboundLevelEventPacket(2001, p.getPos(), cover, p.isGlobalEvent());
            }
        } else if (msg instanceof ClientboundLevelParticlesPacket p
                && p.particle() instanceof net.minecraft.core.particles.BlockParticleOption b) {
            int id = Block.getId(b.getState());
            int cover = effectCover(owner, BlockPos.containing(p.x(), p.y(), p.z()), id);
            if (cover != 0) {
                effects.increment();
                var particle =
                        new net.minecraft.core.particles.BlockParticleOption(
                                b.getType(), Block.stateById(cover));
                return new ClientboundLevelParticlesPacket(
                        particle,
                        p.overrideLimiter(),
                        p.alwaysShow(),
                        p.x(),
                        p.y(),
                        p.z(),
                        p.xDist(),
                        p.yDist(),
                        p.zDist(),
                        p.xMaxSpeed(),
                        p.yMaxSpeed(),
                        p.zMaxSpeed(),
                        p.count(),
                        p.randomizationType());
            }
        } else if (msg instanceof ClientboundBlockEntityDataPacket p
                && p.getType() == net.minecraft.world.level.block.entity.BlockEntityTypes.PISTON) {
            var safe = Motion.mask(p.getTag(), owner.plugin.ores, owner.dimension, p.getPos());
            if (safe != p.getTag())
                return new ClientboundBlockEntityDataPacket(p.getPos(), p.getType(), safe);
        } else if (msg instanceof ClientboundForgetLevelChunkPacket p) {
            owner.forget(p.pos().x(), p.pos().z());
        } else if (msg instanceof ClientboundLoginPacket
                || msg instanceof ClientboundRespawnPacket) {
            var spawn =
                    msg instanceof ClientboundLoginPacket login
                            ? login.commonPlayerSpawnInfo()
                            : ((ClientboundRespawnPacket) msg).commonPlayerSpawnInfo();
            int sections = spawn.dimensionType().value().height() >>> 4;
            // Same-level respawn (including cosmetic refresh) retains client chunks.
            // A login, dimension switch or different vertical layout does not.
            if (msg instanceof ClientboundRespawnPacket
                    && owner.sectionCount == sections
                    && owner.low == spawn.dimensionType().value().minY()
                    && owner.dimension.equals(spawn.dimension().identifier().toString())) {
                owner.latest = null;
                owner.invalidateSight(Long.MIN_VALUE);
                owner.revision++;
                return msg;
            }
            owner.clear();
            owner.sectionCount = sections;
            owner.low = spawn.dimensionType().value().minY();
            owner.mask = owner.plugin.ores.mask(spawn.dimension().identifier().toString());
            owner.dimension = spawn.dimension().identifier().toString();
            owner.protecting = owner.plugin.protects(owner.dimension);
        } else if (msg instanceof ClientboundPlayerPositionPacket) {
            // Fence pre-teleport work, even for a position correction with no
            // translation. The next scheduler eye decides whether to rescan.
            owner.latest = null;
        } else if (msg instanceof ClientboundBundlePacket p) {
            // Ordinary entity bundles dominate. Allocate only on the first
            // changed packet, and never run map twice on their stateful prefix.
            ArrayList<Packet<? super ClientGamePacketListener>> list = null;
            int prefix = 0;
            for (var sub : p.subPackets()) {
                Object v = map(owner, sub);
                if (list == null && v == sub) {
                    prefix++;
                    continue;
                }
                if (list == null) {
                    list = new ArrayList<>(prefix + 1);
                    var prior = p.subPackets().iterator();
                    for (int i = 0; i < prefix; i++) list.add(prior.next());
                }
                list.add((Packet<? super ClientGamePacketListener>) v);
            }
            if (list != null) return new ClientboundBundlePacket(list);
        }
        return msg;
    }

    private static int effectCover(View owner, BlockPos p, int id) {
        if (id < 0 || id >= owner.mask.length) return 0;
        if (owner.mask[id] == 0) return 0;
        Tracked col = owner.columns.get(key(p.getX() >> 4, p.getZ() >> 4));
        if (col == null) return owner.mask[id];
        int i = col.index(p.getX(), p.getY(), p.getZ());
        if (col.disclosed.contains(i) && owner.plugin.ores.same(col.get(i), id)) return 0;
        return Hosts.cover(col.records, i, id, owner.mask[id]);
    }
}
