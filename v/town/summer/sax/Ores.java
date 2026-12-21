package town.summer.sax;

import static net.minecraft.world.level.block.Blocks.*;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.*;

import java.util.*;

/** Finite block allowlist. Block-state IDs are resolved once for this server build. */
final class Ores {
    private static final List<Block> ALL =
            List.of(
                    COAL_ORE,
                    DEEPSLATE_COAL_ORE,
                    COPPER_ORE,
                    DEEPSLATE_COPPER_ORE,
                    IRON_ORE,
                    DEEPSLATE_IRON_ORE,
                    GOLD_ORE,
                    DEEPSLATE_GOLD_ORE,
                    REDSTONE_ORE,
                    DEEPSLATE_REDSTONE_ORE,
                    LAPIS_ORE,
                    DEEPSLATE_LAPIS_ORE,
                    DIAMOND_ORE,
                    DEEPSLATE_DIAMOND_ORE,
                    EMERALD_ORE,
                    DEEPSLATE_EMERALD_ORE,
                    NETHER_GOLD_ORE,
                    NETHER_QUARTZ_ORE,
                    ANCIENT_DEBRIS);
    private static final List<String> LEGACY =
            List.of("diamond_ore", "deepslate_diamond_ore", "ancient_debris");
    private final int[] surface, nether, end;
    final int[] kind;
    final Map<String, Block> enabled = new LinkedHashMap<>();
    final String description;

    Ores(SummerAntiXray plugin) {
        var config = plugin.getConfig();
        if (!config.isList("targets"))
            throw new IllegalArgumentException("targets 需要使用列表，例如 [all]");
        var list = config.getStringList("targets");
        var allowed = new LinkedHashMap<String, Block>();
        for (Block b : ALL) allowed.put(BuiltInRegistries.BLOCK.getKey(b).getPath(), b);
        if (list.equals(LEGACY)
                && !config.contains("config-version", true)
                && config.getBoolean("natural-lapis", true)) {
            plugin.getLogger()
                    .warning("检测到旧版默认三矿配置，本次启动已升级为全部 19 种。若需固定原列表，请设置 config-version: 2 后重启。");
            list = List.of("all");
        }
        if (list.equals(List.of("all"))) enabled.putAll(allowed);
        else
            for (String name : list) {
                if (!allowed.containsKey(name))
                    throw new IllegalArgumentException("targets 不支持 " + name + "，请填写原版矿石方块名。");
                enabled.put(name, allowed.get(name));
            }
        if (enabled.isEmpty()) throw new IllegalArgumentException("targets 为空，请设置 [all] 或指定矿石。");
        description =
                enabled.size() == ALL.size()
                        ? "全部 19 种（煤、铜、铁、金、红石、青金石、钻石、绿宝石及深层变种，下界金矿、石英、远古残骸）"
                        : "自定义 " + enabled.size() + "/19 种 " + String.join(", ", enabled.keySet());
        if (enabled.size() != ALL.size())
            plugin.getLogger().warning("保留" + description + "。如需全矿，请设置 targets: [all]。");
        int n = Block.BLOCK_STATE_REGISTRY.size();
        surface = new int[n];
        nether = new int[n];
        end = new int[n];
        kind = new int[n];
        for (var entry : enabled.entrySet()) {
            Block ore = entry.getValue();
            Block cover =
                    entry.getKey().startsWith("deepslate_")
                            ? DEEPSLATE
                            : ore == ANCIENT_DEBRIS
                                            || ore == NETHER_GOLD_ORE
                                            || ore == NETHER_QUARTZ_ORE
                                    ? NETHERRACK
                                    : STONE;
            for (var state : ore.getStateDefinition().getPossibleStates()) {
                int id = Block.getId(state);
                surface[id] = Block.getId(cover.defaultBlockState());
                nether[id] = Block.getId(NETHERRACK.defaultBlockState());
                end[id] = Block.getId(END_STONE.defaultBlockState());
                kind[id] = Block.getId(ore.defaultBlockState());
            }
        }
    }

    int[] mask(String dimension) {
        return switch (dimension) {
            case "minecraft:the_nether" -> nether;
            case "minecraft:the_end" -> end;
            default -> surface;
        };
    }

    boolean same(int a, int b) {
        return a == b || a >= 0 && b >= 0 && kind[a] != 0 && kind[a] == kind[b];
    }
}
