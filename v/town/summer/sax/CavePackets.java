package town.summer.sax;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.List;
import java.util.Set;

/** 可选能力单独探测。只有区块、独立光照和绝对传送三条路径都可读才启用。 */
final class CavePackets {
    private final Method initial, light, x, z, skyMask, blockMask, emptySky, emptyBlock, sky, block;
    private final Method flags, change, position;

    CavePackets() throws NoSuchMethodException {
        initial = ClientboundLevelChunkWithLightPacket.class.getMethod("lightData");
        Class<?> update = ClientboundLightUpdatePacket.class;
        light = update.getMethod("lightData");
        x = update.getMethod("x");
        z = update.getMethod("z");
        Class<?> data = ClientboundLightUpdatePacketData.class;
        skyMask = data.getMethod("skyYMask");
        blockMask = data.getMethod("blockYMask");
        emptySky = data.getMethod("emptySkyYMask");
        emptyBlock = data.getMethod("emptyBlockYMask");
        sky = data.getMethod("skyUpdates");
        block = data.getMethod("blockUpdates");
        Class<?> teleport = ClientboundPlayerPositionPacket.class;
        flags = teleport.getMethod("relatives");
        change = teleport.getMethod("change");
        position = change.getReturnType().getMethod("position");
        if (!Set.class.isAssignableFrom(flags.getReturnType())
                || !List.class.isAssignableFrom(sky.getReturnType()) || !List.class.isAssignableFrom(block.getReturnType())
                || skyMask.getReturnType() != BitSet.class || blockMask.getReturnType() != BitSet.class
                || emptySky.getReturnType() != BitSet.class || emptyBlock.getReturnType() != BitSet.class
                || position.getReturnType() != Vec3.class || initial.getReturnType() != data
                || light.getReturnType() != data || x.getReturnType() != int.class || z.getReturnType() != int.class)
            throw new NoSuchMethodException("lightData / position");
    }

    View.Eye destination(ClientboundPlayerPositionPacket packet) throws ReflectiveOperationException {
        for (Object flag : (Set<?>) flags.invoke(packet)) {
            String name = ((Enum<?>) flag).name();
            if (name.equals("X") || name.equals("Y") || name.equals("Z")) return null;
        }
        Vec3 point = (Vec3) position.invoke(change.invoke(packet));
        return new View.Eye(point.x, point.y + 1.62, point.z);
    }

    void initial(CaveView.Layer[] layers, ClientboundLevelChunkWithLightPacket packet)
            throws ReflectiveOperationException {
        apply(layers, initial.invoke(packet));
    }

    void update(View view, ClientboundLightUpdatePacket packet) throws ReflectiveOperationException {
        Tracked column = view.columns.get(View.key((int) x.invoke(packet), (int) z.invoke(packet)));
        if (column != null && column.caves != null && apply(column.caves, light.invoke(packet)))
            view.caves.changed(column, 0, column.caves.length * 4096 - 1, false);
    }

    private boolean apply(CaveView.Layer[] layers, Object data) throws ReflectiveOperationException {
        return apply(layers, true, (BitSet) skyMask.invoke(data), (BitSet) emptySky.invoke(data),
                        (List<?>) sky.invoke(data))
                | apply(layers, false, (BitSet) blockMask.invoke(data), (BitSet) emptyBlock.invoke(data),
                        (List<?>) block.invoke(data));
    }

    private static boolean apply(CaveView.Layer[] layers, boolean sky, BitSet present, BitSet empty,
            List<?> updates) {
        boolean changed = false;
        int cursor = 0;
        // 线上的第 0 段位于世界最低段下方，也会占用一份光照数组。
        for (int bit = 0; bit <= layers.length; bit++) {
            byte[] data = present.get(bit) ? (byte[]) updates.get(cursor++) : null;
            if (bit == 0 || (data == null && !empty.get(bit))) continue;
            CaveView.Layer layer = layers[bit - 1];
            BitSet lit = decode(data);
            BitSet previous = sky ? layer.sky : layer.light;
            if (previous == lit || (previous != CaveView.UNKNOWN && lit != CaveView.UNKNOWN
                    && java.util.Objects.equals(previous, lit))) continue;
            if (sky) layer.sky = lit;
            else layer.light = lit;
            layer.darkAir = null;
            changed = true;
        }
        return changed;
    }

    private static BitSet decode(byte[] data) {
        if (data == null) return null;
        if (data.length != 2048) return CaveView.UNKNOWN;
        BitSet lit = new BitSet(4096);
        for (int i = 0; i < data.length; i++) {
            int value = data[i] & 255;
            if ((value & 15) != 0) lit.set(i << 1);
            if ((value & 240) != 0) lit.set((i << 1) + 1);
        }
        return lit.isEmpty() ? null : lit;
    }
}
