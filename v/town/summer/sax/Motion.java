package town.summer.sax;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;

import java.lang.reflect.*;
import java.util.*;

/** Copy only a moving piston's protected payload. Never mutate the shared entity/tag. */
final class Motion {
    private static final Field TYPE, TAG, XZ, Y;
    private static final Constructor<?> COPY;

    static {
        try {
            var t =
                    Class.forName(
                            "net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData$BlockEntityInfo");
            TYPE = t.getDeclaredField("type");
            TAG = t.getDeclaredField("tag");
            XZ = t.getDeclaredField("packedXZ");
            Y = t.getDeclaredField("y");
            COPY =
                    t.getDeclaredConstructor(
                            byte.class, short.class, BlockEntityType.class, Optional.class);
            AccessibleObject.setAccessible(new AccessibleObject[] {TYPE, TAG, XZ, Y, COPY}, true);
        } catch (ReflectiveOperationException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    static List<?> entities(List<?> list, Ores ores, SummerAntiXray.Key chunk) throws Exception {
        ArrayList<Object> copy = null;
        for (int i = 0; i < list.size(); i++) {
            var entry = list.get(i);
            if (TYPE.get(entry) != BlockEntityTypes.PISTON) continue;
            var tag = (CompoundTag) ((Optional<?>) TAG.get(entry)).orElse(null);
            int xz = (byte) XZ.get(entry) & 255;
            var next =
                    mask(
                            tag,
                            ores,
                            chunk.dimension(),
                            new BlockPos(
                                    (chunk.x() << 4) + (xz >>> 4),
                                    (short) Y.get(entry),
                                    (chunk.z() << 4) + (xz & 15)));
            if (tag == next) continue;
            if (copy == null) copy = new ArrayList<>(list);
            copy.set(
                    i,
                    COPY.newInstance(
                            XZ.get(entry),
                            Y.get(entry),
                            BlockEntityTypes.PISTON,
                            Optional.of(next)));
        }
        return copy == null ? list : copy;
    }

    static CompoundTag mask(CompoundTag source, Ores ores, String dimension, BlockPos pos) {
        if (source == null) return null;
        String name =
                source.getCompound("blockState")
                        .map(t -> t.getStringOr("Name", ""))
                        .orElse(source.getStringOr("blockState", ""));
        if (!name.startsWith("minecraft:")) return source;
        Block ore = ores.enabled.get(name.substring(10));
        if (ore == null) return source;
        int id = Block.getId(ore.defaultBlockState());
        int cover = ores.mask(dimension)[id];
        if (Hosts.isLapis(id) && dimension.equals("minecraft:overworld")) {
            var move = Hosts.moving(pos);
            if (move != null && (move.pair() >>> 16) == id)
                cover = Hosts.background(move.key(), move.pair());
        }
        return substitute(
                source,
                net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(Block.stateById(cover).getBlock())
                        .toString());
    }

    private static CompoundTag substitute(CompoundTag source, String cover) {
        var copy = source.copy();
        var state = copy.getCompound("blockState");
        if (state.isPresent()) {
            state.get().putString("Name", cover);
            state.get().remove("Properties");
        } else copy.putString("blockState", cover);
        ProjectionStats.effects.increment();
        return copy;
    }
}
