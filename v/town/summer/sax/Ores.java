package town.summer.sax;

import static net.minecraft.world.level.block.Blocks.*;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.*;

import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

/** Finite block allowlist. Block-state IDs are resolved once for this server build. */
final class Ores {
    private static final List<Block> ORES =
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

    static BitSet miningStates() {
        BitSet ids = new BitSet();
        for (Block ore : ORES)
            for (var state : ore.getStateDefinition().getPossibleStates()) ids.set(Block.getId(state));
        return ids;
    }

    static boolean scarce(int id) {
        return id == Block.getId(DIAMOND_ORE.defaultBlockState())
                || id == Block.getId(DEEPSLATE_DIAMOND_ORE.defaultBlockState())
                || id == Block.getId(ANCIENT_DEBRIS.defaultBlockState());
    }

    static String nameOf(int state) {
        return BuiltInRegistries.BLOCK.getKey(Block.stateById(state).getBlock()).getPath();
    }

    Ores(JavaPlugin plugin) {
        var config = plugin.getConfig();
        if (!config.isList("targets"))
            throw new IllegalArgumentException("targets 需要使用列表，例如 [all]");
        var list = config.getStringList("targets");
        var allowed = new LinkedHashMap<String, Block>();
        for (Block b : ORES) allowed.put(BuiltInRegistries.BLOCK.getKey(b).getPath(), b);
        if (list.equals(LEGACY)
                && !config.contains("config-version", true)
                && config.getBoolean("natural-lapis", true)) {
            plugin.getLogger()
                    .warning("检测到旧版默认三矿配置，本次启动已升级为全部 19 种。若需固定原列表，请设置 config-version: 2 后重启。");
            list = List.of("all");
        }
        // Keep the meaning of "all" on upgrades. Raw storage blocks require explicit consent.
        if (list.contains("all")) enabled.putAll(allowed);
        allowed.put("raw_iron_block", RAW_IRON_BLOCK);
        allowed.put("raw_copper_block", RAW_COPPER_BLOCK);
        for (String name : list) {
            if (name.equals("all")) continue;
            Block block = allowed.get(name);
            if (block == null || list.contains("all") && ORES.contains(block))
                throw new IllegalArgumentException(
                        "请检查 targets 中的 " + name + "。all 只能与 raw_iron_block、raw_copper_block 组合。");
            enabled.put(name, block);
        }
        if (enabled.isEmpty()) throw new IllegalArgumentException("targets 为空，请设置 [all] 或指定矿石。");
        boolean all = enabled.values().containsAll(ORES);
        description = all
                ? "全部 19 种矿石"
                        + (enabled.containsValue(RAW_IRON_BLOCK) ? "、粗铁块" : "")
                        + (enabled.containsValue(RAW_COPPER_BLOCK) ? "、粗铜块" : "")
                : "自定义 " + enabled.size() + " 种 " + String.join(", ", enabled.keySet());
        if (enabled.containsValue(RAW_IRON_BLOCK) || enabled.containsValue(RAW_COPPER_BLOCK))
            plugin.getLogger().info("已选粗矿块也会隐藏玩家放置的同类方块，通视后恢复。仅保护矿石可设 targets: [all]。");
        if (!all)
            plugin.getLogger().warning("保留" + description + "。如需全矿，请设置 targets: [all]。");
        int n = Block.BLOCK_STATE_REGISTRY.size();
        surface = new int[n];
        nether = new int[n];
        end = new int[n];
        kind = new int[n];
        for (var entry : enabled.entrySet()) {
            Block ore = entry.getValue();
            Block cover = switch (entry.getKey()) {
                case "raw_iron_block" -> TUFF;
                case "raw_copper_block" -> GRANITE;
                case "ancient_debris", "nether_gold_ore", "nether_quartz_ore" -> NETHERRACK;
                default -> entry.getKey().startsWith("deepslate_") ? DEEPSLATE : STONE;
            };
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
