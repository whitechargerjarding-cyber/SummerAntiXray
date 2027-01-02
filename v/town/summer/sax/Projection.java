package town.summer.sax;

import static town.summer.sax.ProjectionStats.*;
import static town.summer.sax.View.distance;
import static town.summer.sax.View.key;

import town.summer.sax.SummerAntiXray.Key;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.level.block.Block;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 只在连接自己的 Netty 事件循环内按发送顺序处理，原包可能被多个玩家共享。 */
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

    static Object map(View owner, Object packet) throws Exception {
        // 登录和重生可以改变保护范围，即使上一个世界不受保护也必须先处理。
        if (packet instanceof ClientboundBundlePacket bundle) return bundle(owner, bundle);
        if (packet instanceof ClientboundLoginPacket login) {
            enterWorld(owner, login.commonPlayerSpawnInfo(), false);
            return packet;
        }
        if (packet instanceof ClientboundRespawnPacket respawn) {
            enterWorld(owner, respawn.commonPlayerSpawnInfo(), true);
            return packet;
        }
        if (!owner.protecting && !owner.dimension.isEmpty()) return packet;

        if (packet instanceof ClientboundLevelChunkWithLightPacket p) return chunk(owner, p);
        if (owner.caves != null && packet instanceof ClientboundLightUpdatePacket light)
            owner.plugin.cavePackets.update(owner, light);
        if (packet instanceof ClientboundBlockUpdatePacket p) return new Delta(owner, owner.mask).project(p);
        if (packet instanceof ClientboundSectionBlocksUpdatePacket p) return new Delta(owner, owner.mask).project(p);
        if (packet instanceof ClientboundForgetLevelChunkPacket p) {
            owner.forget(p.pos().x(), p.pos().z());
        } else if (packet instanceof ClientboundPlayerPositionPacket position) {
            if (owner.caves != null) owner.caves.teleport(owner.plugin.cavePackets.destination(position));
            // 先阻止传送前的结果发布，下一次玩家回调再决定是否重算。
            owner.latest = null;
        } else if (packet instanceof ClientboundLevelEventPacket p && p.getType() == 2001) {
            int cover = effectCover(owner, p.getPos(), p.getData());
            if (cover == 0) return p;
            effects.increment();
            return new ClientboundLevelEventPacket(2001, p.getPos(), cover, p.isGlobalEvent());
        } else if (packet instanceof ClientboundLevelParticlesPacket p
                && p.particle() instanceof BlockParticleOption block) {
            return particles(owner, p, block);
        } else if (packet instanceof ClientboundBlockEntityDataPacket p
                && p.getType() == net.minecraft.world.level.block.entity.BlockEntityTypes.PISTON) {
            var safe = Motion.mask(p.getTag(), owner.plugin.ores, owner.dimension, p.getPos());
            if (safe != p.getTag()) return new ClientboundBlockEntityDataPacket(p.getPos(), p.getType(), safe);
        }
        return packet;
    }

    private static void enterWorld(View owner, CommonPlayerSpawnInfo spawn, boolean respawn) {
        // 回到同名世界也不能沿用切换前的异步诊断。
        owner.worldEpoch++;
        String dimension = Compatibility.dimensionId(spawn.dimension());
        var type = spawn.dimensionType().value();
        int sections = type.height() >>> 4;
        // 同世界重生会保留客户端区块。重新登录或高度布局改变则必须丢弃旧列。
        if (respawn && owner.dimension.equals(dimension)
                && owner.sectionCount == sections && owner.low == type.minY()) {
            owner.latest = null;
            if (owner.caves != null) owner.caves.teleport(null);
            owner.invalidateSight(Long.MIN_VALUE);
            owner.revision++;
            return;
        }
        owner.clear();
        owner.sectionCount = sections;
        owner.low = type.minY();
        owner.mask = owner.plugin.ores.mask(dimension);
        owner.dimension = dimension;
        owner.protecting = owner.plugin.protects(dimension);
        if (owner.protecting && owner.plugin.cavePackets != null && dimension.equals("minecraft:overworld"))
            owner.caves = new CaveView(owner);
    }

    private static ClientboundLevelChunkWithLightPacket chunk(
            View owner, ClientboundLevelChunkWithLightPacket packet) throws Exception {
        if (owner.dimension.isEmpty()) throw new IllegalStateException("chunk before login");
        long start = System.nanoTime();
        int x = packet.x(), z = packet.z();
        long position = key(x, z);
        var worldKey = new Key(owner.dimension, x, z);
        var data = packet.chunkData();
        byte[] raw = (byte[]) RAW.get(data);
        var shared = owner.plugin.acquire(worldKey, raw, owner.low, owner.sectionCount);
        var next = new Tracked(worldKey, shared);

        // 先安装新列。重发时必须在新地形上复核，不能沿用旧墙体的通视结果。
        var previous = owner.columns.put(position, next);
        owner.adjacent(x, z);
        CaveView caves = owner.caves;
        if (previous != null && caves != null) caves.forget(previous);
        if (previous != null) {
            owner.active.remove(previous);
            try {
                recheckVisible(owner, previous, next);
            } finally {
                // 旧列已从连接移除。即使复核失败，断开连接时也只会释放新列。
                owner.plugin.release(previous.worldKey, previous.shared);
            }
        }
        var air = caves == null ? null : caves.install(next, packet);
        byte[] payload = shared.column.project(owner.mask, next.disclosed, air);
        if (distance(position, owner.eyeColumn) <= 1) owner.prioritize(position);
        if (previous == null) {
            // 未收到的列按遮挡处理。新列到达只会打开新视线，已有通视仍然有效。
            owner.arrivals++;
        } else {
            owner.invalidateSight(Long.MIN_VALUE);
            owner.revision++;
        }

        var entities = (List<?>) ENTITIES.get(data);
        var safe = Motion.entities(entities, owner.plugin.ores, worldKey);
        if (shared.column.raw != payload || safe != entities) {
            packet = copyChunk(packet, payload, safe);
            projected.increment();
        }
        long elapsed = System.nanoTime() - start;
        decodeNs.add(elapsed);
        peakDecode.accumulate(elapsed);
        if (elapsed > 1_000_000) slow.increment();
        if (owner.watch != null) owner.watch.column(worldKey, shared.column, payload);
        return packet;
    }

    private static void recheckVisible(View owner, Tracked previous, Tracked next) {
        var eye = owner.latest;
        Column column = next.shared.column;
        if (eye == null || previous.disclosed.isEmpty()
                || previous.shared.column.minimum != column.minimum) return;

        var proof = new Sight(owner, false);
        proof.begin(eye);
        var visible = new IntOpenHashSet();
        for (var it = previous.disclosed.iterator(); it.hasNext(); ) {
            int index = it.nextInt();
            int id = column.state(index);
            if (id < 0 || owner.mask[id] == 0 || !owner.plugin.ores.same(previous.get(index), id)) continue;
            int x = next.blockX(index), y = next.blockY(index), z = next.blockZ(index);
            if (!proof.sealed(x, y, z) && proof.visible(x, y, z)) visible.add(index);
        }
        stateReads.add(proof.reads);
        rays.add(proof.rayCount);
        if (visible.isEmpty() || eye != owner.latest || proof.rule() != owner.plugin.rules.current())
            return;
        owner.replace(next, visible);
        retained.add(visible.size());
    }

    private static ClientboundLevelChunkWithLightPacket copyChunk(
            ClientboundLevelChunkWithLightPacket packet, byte[] payload, List<?> entities)
            throws ReflectiveOperationException {
        var data = COPY.newInstance(packet.chunkData().getHeightmaps(), payload, entities);
        return new ClientboundLevelChunkWithLightPacket(packet.x(), packet.z(), data, packet.lightData());
    }

    @SuppressWarnings("unchecked")
    private static ClientboundBundlePacket bundle(View owner, ClientboundBundlePacket packet) throws Exception {
        // 第一次替换才复制前缀。前缀可能已经改过视图，不能再调用 map。
        ArrayList<Packet<? super ClientGamePacketListener>> result = null;
        int prefix = 0;
        for (var child : packet.subPackets()) {
            Object mapped = map(owner, child);
            if (result == null && mapped == child) {
                prefix++;
                continue;
            }
            if (result == null) {
                result = new ArrayList<>(prefix + 1);
                var prior = packet.subPackets().iterator();
                for (int i = 0; i < prefix; i++) result.add(prior.next());
            }
            result.add((Packet<? super ClientGamePacketListener>) mapped);
        }
        return result == null ? packet : new ClientboundBundlePacket(result);
    }

    private static ClientboundLevelParticlesPacket particles(
            View owner, ClientboundLevelParticlesPacket p, BlockParticleOption block) {
        int id = Block.getId(block.getState());
        int cover = effectCover(owner, BlockPos.containing(p.x(), p.y(), p.z()), id);
        if (cover == 0) return p;
        effects.increment();
        var particle = new BlockParticleOption(block.getType(), Block.stateById(cover));
        return new ClientboundLevelParticlesPacket(
                particle, p.overrideLimiter(), p.alwaysShow(),
                p.x(), p.y(), p.z(), p.xDist(), p.yDist(), p.zDist(),
                p.xMaxSpeed(), p.yMaxSpeed(), p.zMaxSpeed(), p.count(), p.randomizationType());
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
