package town.summer.sax;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** 仅供管理员按需运行。在内存中核对实际适配器的隐藏、恢复和普通方块，不访问世界。 */
final class Doctor {
    private Doctor() {}

    static int verify(Ores ores) {
        Projection.checkCodec();
        var states = new ArrayList<Integer>();
        for (Block ore : ores.enabled.values())
            for (var state : ore.getStateDefinition().getPossibleStates()) states.add(Block.getId(state));
        int targets = states.size();
        if (targets == 0) throw new IllegalStateException("没有配置矿石");
        for (Block block : List.of(Blocks.MOSSY_COBBLESTONE, Blocks.OBSIDIAN, Blocks.CHEST, Blocks.ENDER_CHEST))
            states.add(Block.getId(block.defaultBlockState()));

        byte[] sample = sample(states);
        var visible = new IntOpenHashSet();
        for (int i = 0; i < targets; i++) visible.add(i);
        for (String world : List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end")) {
            int[] mask = ores.mask(world);
            Column column = new Column(sample, 0, mask, null, 1, false);
            if (column.ores.length != targets) throw new IllegalStateException("矿位索引数量异常");
            byte[] restored = column.withVisible(mask, visible);
            for (int i = 0; i < states.size(); i++) {
                int original = states.get(i);
                int expected = i < targets ? mask[original] : original;
                if (i < targets && (expected == 0 || mask[expected] != 0)
                        || column.state(i) != original
                        || Column.readState(column.masked, i) != expected
                        || Column.readState(restored, i) != original)
                    throw new IllegalStateException(world + " 状态转换异常 " + Block.stateById(original));
            }
        }
        return targets;
    }

    // 5 位调色板，第 0 项为空气。每个样本占一个格，后面补齐到 4096 格。
    private static byte[] sample(List<Integer> states) {
        var out = new ByteArrayOutputStream(3000);
        ChunkLayout.writeCounters(out, states.size());
        out.write(5);
        Column.put(out, states.size() + 1);
        Column.put(out, Block.getId(Blocks.AIR.defaultBlockState()));
        for (int state : states) Column.put(out, state);
        ChunkLayout.writeLength(out, (4096 + 11) / 12);
        for (int start = 0; start < 4096; start += 12) {
            long word = 0;
            for (int i = 0; i < 12 && start + i < states.size(); i++)
                word |= (long) (1 + start + i) << (i * 5);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (word >>> shift));
        }
        out.write(0);
        Column.put(out, 0);
        ChunkLayout.writeLength(out, 0);
        return out.toByteArray();
    }
}
