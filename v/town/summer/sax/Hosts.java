package town.summer.sax;

import static town.summer.sax.SummerAntiXray.Key;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;

import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockFace;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.world.*;
import org.bukkit.persistence.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Version-locked to the 26.3 global state registry. A missing position means unknown. Each pair
 * contains local index, source, cross-column bit, actual ore ID and complete host ID. Default hosts
 * are explicit too. Arrays published to the packet path are immutable.
 */
final class Hosts implements Listener {
    static final NamespacedKey TAG = new NamespacedKey("summerantixray", "hosts_26_3_v2");
    // v2 only. v1-only columns take the ordinary missing-data fallback.
    // 0..16 local, 17..19 path, 20 ore cross, 23 display cross, 24..26 display.
    static final int LAYER = 24, CROSS = 1 << 23;
    static final int[] states = new int[6]; // original, clay, tuff, andesite, gravel, diorite
    private static java.lang.reflect.Field tag;
    static final int INDEX = 0x1ffff;
    static final ConcurrentHashMap<Key, int[]> live = new ConcurrentHashMap<>();
    private static int lapis = -1, deepLapis = -1;

    static boolean isLapis(int id) {
        return id >= 0 && (id == lapis || id == deepLapis);
    }

    static boolean natural(int[] a, int i, int id) {
        if (a == null || !isLapis(id)) return false;
        int j = find(a, i);
        return j >= 0
                && ((a[j] >>> 17) & 7) >= 6
                && (a[j + 1] >>> 16) == id
                && (a[j + 1] & 65535) != 0;
    }

    private final JavaPlugin plugin;

    private Hosts(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    static void install(JavaPlugin plugin) throws Exception {
        MethodHandle writer =
                MethodHandles.lookup()
                        .findStatic(
                                Hosts.class,
                                "write",
                                MethodType.methodType(
                                        int.class,
                                        Object.class,
                                        Object.class,
                                        Object.class,
                                        Object.class,
                                        int.class,
                                        int.class,
                                        int.class));
        Class.forName("sax.gen.Kernel", true, null)
                .getMethod("bind", Object.class, Object.class, Object.class, MethodHandle.class)
                .invoke(
                        null,
                        Blocks.DIAMOND_ORE.defaultBlockState(),
                        Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(),
                        Blocks.ANCIENT_DEBRIS.defaultBlockState(),
                        writer);
        var a = Blocks.LAPIS_ORE.defaultBlockState();
        var b = Blocks.DEEPSLATE_LAPIS_ORE.defaultBlockState();
        Class.forName("sax.gen.Kernel", true, null)
                .getMethod("bindLapis", Object.class, Object.class)
                .invoke(null, a, b);
        lapis = Block.getId(a);
        deepLapis = Block.getId(b);
        {
            Block[] blocks = {
                Blocks.CLAY, Blocks.TUFF, Blocks.ANDESITE, Blocks.GRAVEL, Blocks.DIORITE
            };
            for (int i = 0; i < blocks.length; i++)
                states[i + 1] = Block.getId(blocks[i].defaultBlockState());
            tag = TagMatchTest.class.getDeclaredField("tag");
            tag.setAccessible(true);
            MethodHandle handler =
                    MethodHandles.lookup()
                            .findStatic(
                                    Hosts.class,
                                    "advance",
                                    MethodType.methodType(
                                            boolean.class,
                                            Object.class,
                                            Object.class,
                                            Object.class,
                                            Object.class,
                                            Object.class,
                                            int.class,
                                            int.class,
                                            int.class));
            Class.forName("sax.gen.Kernel", true, null)
                    .getMethod("bindBackground", MethodHandle.class)
                    .invoke(null, handler);
        }
        plugin.getServer().getPluginManager().registerEvents(new Hosts(plugin), plugin);
        plugin.getLogger().info("私有生成记录已接入。");
    }

    static int index(BlockPos pos, int low) {
        return ((pos.getY() - low) << 8) | ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
    }

    static int find(int[] a, int i) {
        if (a == null) return -1;
        int l = 0, h = a.length / 2;
        while (l < h) {
            int m = (l + h) >>> 1;
            int key = a[m * 2] & INDEX;
            if (key < i) l = m + 1;
            else if (key > i) h = m;
            else return m * 2;
        }
        return -(2 * l + 1);
    }

    static int cover(int[] a, int i, int ore, int fallback) {
        if (a == null || fallback == 0) return fallback;
        int j = find(a, i);
        if (j < 0 || (a[j + 1] >>> 16) != ore || (a[j + 1] & 65535) == 0) return fallback;
        return background(a[j], a[j + 1]);
    }

    static int background(int key, int pair) {
        int layer = (key >>> LAYER) & 7;
        return layer < states.length && states[layer] != 0 ? states[layer] : pair & 65535;
    }

    static int display(int key, int code, boolean cross) {
        return (key & ~((7 << LAYER) | CROSS)) | (code << LAYER) | (cross ? CROSS : 0);
    }

    private static boolean accepts(int state, BlockState proposed, boolean ground) {
        BlockState surface = Block.stateById(state);
        return surface != proposed
                && surface.is(
                        ground
                                ? BlockTags.LUSH_GROUND_REPLACEABLE
                                : BlockTags.BASE_STONE_OVERWORLD);
    }

    // Only an actual rejection from a whitelisted deterministic source reaches here.
    // The ground patch also uses a tag but can have an ambiguous wet surface.
    // The live world and RNG are never written. Each later attempt sees the
    // previous display material: tuff is base stone, clay is not.
    static boolean advance(
            Object old,
            Object level,
            Object at,
            Object candidate,
            Object source,
            int layer,
            int x,
            int z)
            throws IllegalAccessException {
        BlockPos pos = (BlockPos) at;
        int code =
                switch (layer) {
                    case 1, 3 -> 1;
                    case 2 -> 2;
                    case 4, 5, 6 -> layer - 1;
                    default -> 0;
                };
        if (code == 0) return false;
        BlockState proposed;
        if (layer == 3) {
            if (candidate != Blocks.CLAY.defaultBlockState()
                    || !(source instanceof net.minecraft.core.HolderSet<?> set)
                    || !set.unwrapKey()
                            .filter(BlockTags.LUSH_GROUND_REPLACEABLE::equals)
                            .isPresent()) return false;
            proposed = (BlockState) candidate;
        } else {
            var rule = (BlockReplacement) candidate;
            var feature = (OreFeature) source;
            if (feature.getClass() != OreFeature.class
                    || feature.discardChanceOnAirExposure() != 0f
                    || feature.targetStates().size() != 1
                    || rule.target().getClass() != TagMatchTest.class
                    || !BlockTags.BASE_STONE_OVERWORLD.equals(tag.get(rule.target()))
                    || Block.getId(rule.state()) != states[code]) return false;
            proposed = rule.state();
        }
        var world = (WorldGenLevel) level;
        if (!world.getLevel().dimension().equals(net.minecraft.world.level.Level.OVERWORLD))
            return false;
        var chunk = world.getChunk(pos);
        int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
        if (chunk.getPos().x() != cx || chunk.getPos().z() != cz || chunk.getBlockState(pos) != old)
            return false;
        var data = chunk.persistentDataContainer;
        synchronized (data) {
            int[] a = data.get(TAG, PersistentDataType.INTEGER_ARRAY);
            int j = find(a, index(pos, chunk.getMinY()));
            if (j < 0
                    || (a[j + 1] >>> 16) != Block.getId((BlockState) old)
                    || (((a[j] >>> 17) & 7) == 4 || ((a[j] >>> 17) & 7) == 5)) return false;
            int key = a[j], updated = key;
            if (accepts(background(key, a[j + 1]), proposed, layer == 3))
                updated = display(key, code, cx != (x >> 4) || cz != (z >> 4));
            if (updated == key) return false;
            int[] next = a.clone();
            next[j] = updated;
            data.set(TAG, PersistentDataType.INTEGER_ARRAY, next);
            if (chunk instanceof LevelChunk full)
                live.put(
                        new Key(Compatibility.dimensionId(full.getLevel().dimension()), cx, cz), next);
            return true;
        }
    }

    // Commit only when an actual moving piston finishes as the exact recorded state.
    record Move(int key, int pair) {}

    private static final ConcurrentHashMap<BlockPos, Move> moves = new ConcurrentHashMap<>();

    static Move moving(BlockPos p) {
        return moves.get(p);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void extend(BlockPistonExtendEvent e) {
        track(e.getBlocks(), e.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void retract(BlockPistonRetractEvent e) {
        track(e.getBlocks(), e.getDirection());
    }

    private void track(List<org.bukkit.block.Block> blocks, BlockFace direction) {
        if (lapis < 0) return;
        for (var b : blocks) {
            int id =
                    switch (b.getType()) {
                        case LAPIS_ORE -> lapis;
                        case DEEPSLATE_LAPIS_ORE -> deepLapis;
                        default -> -1;
                    };
            if (id < 0 || !b.getWorld().getKey().toString().equals("minecraft:overworld")) continue;
            BlockPos p = new BlockPos(b.getX(), b.getY(), b.getZ());
            int[] a = live.get(new Key("minecraft:overworld", b.getX() >> 4, b.getZ() >> 4));
            int i = index(p, b.getWorld().getMinHeight());
            if (!natural(a, i, id)) continue;
            int j = find(a, i);
            BlockPos dest = p.offset(direction.getModX(), direction.getModY(), direction.getModZ());
            Move move = new Move(a[j], a[j + 1]);
            moves.put(dest, move);
            plugin.getServer()
                    .getGlobalRegionScheduler()
                    .runDelayed(plugin, t -> moves.remove(dest, move), 20);
        }
    }

    static int write(Object old, Object owner, Object at, Object state, int path, int x, int z) {
        BlockPos p = (BlockPos) at;
        // Bulk generation already obtained this exact section. Resolve only inside its generation
        // region.
        ChunkAccess chunk =
                owner instanceof ChunkAccess c ? c : ((WorldGenLevel) owner).getChunk(p);
        int cx = p.getX() >> 4, cz = p.getZ() >> 4;
        if (chunk.getPos().x() != cx || chunk.getPos().z() != cz)
            throw new IllegalStateException("foreign host");
        int i = index(p, chunk.getMinY());
        if ((i & ~INDEX) != 0) throw new IllegalStateException("height");
        Move moved = null;
        if (path == -2) {
            if (!(old instanceof BlockState prior)
                    || !prior.is(Blocks.MOVING_PISTON)
                    || !(chunk instanceof LevelChunk full)
                    || !full.getLevel()
                            .dimension()
                            .equals(net.minecraft.world.level.Level.OVERWORLD)) return 0;
            moved = moves.remove(p);
            if (moved == null || (moved.pair() >>> 16) != Block.getId((BlockState) state)) return 0;
            path = (moved.key() >>> 17) & 7;
        }
        var data = chunk.persistentDataContainer;
        boolean cross = cx != (x >> 4) || cz != (z >> 4);
        synchronized (data) {
            int[] a = data.get(TAG, PersistentDataType.INTEGER_ARRAY);
            int j = find(a, i);
            if (path < 0 && j < 0) return 0;
            int len = a == null ? 0 : a.length;
            if (path < 0) {
                int[] next = new int[len - 2];
                System.arraycopy(a, 0, next, 0, j);
                System.arraycopy(a, j + 2, next, j, len - j - 2);
                a = next;
            } else {
                if (chunk.getBlockState(p) != state)
                    throw new IllegalStateException("host store mismatch");
                if (j < 0) {
                    j = -1 - j;
                    int[] next = new int[len + 2];
                    if (len > 0) {
                        System.arraycopy(a, 0, next, 0, j);
                        System.arraycopy(a, j, next, j + 2, len - j);
                    }
                    a = next;
                } else a = a.clone();
                int from = Block.getId((BlockState) old), to = Block.getId((BlockState) state);
                if (from <= 0 || from > 65535 || to > 65535)
                    throw new IllegalStateException("unsupported host");
                a[j] = i | (path << 17) | (cross ? 1 << 20 : 0);
                a[j + 1] = (to << 16) | from;
                if (moved != null) {
                    a[j] = (moved.key() & ~INDEX) | i;
                    a[j + 1] = moved.pair();
                }
            }
            if (a.length == 0) data.remove(TAG);
            else data.set(TAG, PersistentDataType.INTEGER_ARRAY, a);
            if (chunk instanceof LevelChunk full) {
                Key key = new Key(Compatibility.dimensionId(full.getLevel().dimension()), cx, cz);
                if (a.length == 0) live.remove(key);
                else live.put(key, a);
            }
        }
        return path < 0 ? -1 : cross ? 2 : 1;
    }

    static Key key(org.bukkit.Chunk c) {
        return new Key(c.getWorld().getKey().toString(), c.getX(), c.getZ());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void load(ChunkLoadEvent e) {
        var chunk = e.getChunk();
        var data = chunk.getPersistentDataContainer();
        int[] a = data.get(TAG, PersistentDataType.INTEGER_ARRAY);
        if (a == null || a.length == 0) {
            live.remove(key(chunk));
            return;
        }
        if ((a.length & 1) != 0) throw new IllegalStateException("invalid host table");
        live.put(key(chunk), a.clone());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void unload(ChunkUnloadEvent e) {
        live.remove(key(e.getChunk()));
    }
}
