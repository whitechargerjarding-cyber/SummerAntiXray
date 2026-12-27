package town.summer.sax;

import static town.summer.sax.Compatibility.dimensionId;
import static town.summer.sax.ProjectionStats.*;

import io.netty.channel.Channel;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.network.ChannelInitializeListenerHolder;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Level;

public final class SummerAntiXray extends JavaPlugin implements Listener {
    private static final net.kyori.adventure.key.Key HOOK =
            net.kyori.adventure.key.Key.key("summerantixray", "projection");
    private static final String HANDLER = "summer_ax";
    private static final List<String> CONFLICTS =
            List.of("NekoAntiXray", "RayTraceAntiXray", "Orebfuscator", "AntiXray");

    private Compatibility compatibility;
    private boolean storageChecked;
    private boolean joint;
    private boolean network;
    private volatile boolean listening;
    private String conflict;
    private Set<String> worlds = Set.of("all");
    private final Set<String> paperWorlds = ConcurrentHashMap.newKeySet();

    final Rules rules = new Rules(this);
    final Map<UUID, View> sessions = new ConcurrentHashMap<>();
    final ConcurrentMap<Key, Shared> cache = new ConcurrentHashMap<>();
    Budget budget;
    Ores ores;
    int[] mask;
    static final AABB[] PASS = new AABB[0];
    AABB[][] shapes;

    private boolean generationReady() throws Exception {
        // 启动参数可以覆盖世界目录，以核心实际打开的路径核对凭据。
        var server = ((CraftServer) getServer()).getServer();
        var dir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        try {
            var kernel = Class.forName("sax.gen.Kernel", false, null);
            if (!Files.isSameFile(dir, Path.of(System.getProperty("sax.world"))))
                throw new IllegalStateException("实际世界目录与生成凭据不一致，请检查 level-name 和启动脚本。");
            if (!getPluginMeta().getVersion().equals(kernel.getMethod("version").invoke(null)))
                throw new IllegalStateException("生成组件未初始化或版本不匹配。请使用同一版本的插件与生成组件。");
            return true;
        } catch (ClassNotFoundException absent) {
            if (Files.exists(dir.resolve(".sax-id"))
                    || Files.exists(dir.resolve(".summer-world"))
                    || Files.exists(dir.resolveSibling(dir.getFileName() + ".sax-key"))
                    || Boolean.getBoolean("sax.hosts"))
                throw new IllegalStateException("该世界已使用私有生成。请恢复原 Agent 启动参数和匹配的世界凭据。");
            return false;
        }
    }

    @Override
    public void onLoad() {
        // Canvas 关服线程需要插件管理器的锁，必须在 enablePlugin 持锁之前检查凭据。
        try {
            compatibility = Compatibility.read(this);
            joint = generationReady();
            if (joint) compatibility.checkGeneration(getServer());
            storageChecked = true;
        } catch (Exception | LinkageError failure) {
            getLogger().severe("无法安全确认世界生成状态，停止启动。" + failure.getMessage());
            var server = ((CraftServer) getServer()).getServer();
            if (!getServer().getWorlds().isEmpty()
                    || compatibility == null
                    || !compatibility.canCloseEarly()) {
                getServer().shutdown();
                return;
            }
            // 仅请求 shutdown 仍可能继续准备强加载区块。
            server.close();
            // Purpur 同步关闭。Canvas 另起线程，启动失败时必须阻止它继续进入 loadLevel。
            while (!server.hasFullyShutdown && server.shutdownThread != Thread.currentThread()) {
                var closing = server.shutdownThread;
                if (closing != null && !closing.isAlive()) break;
                LockSupport.parkNanos(10_000_000L);
            }
        }
    }

    @Override
    public void onEnable() {
        try {
            if (!storageChecked) throw new IllegalStateException("未通过世界生成检查。");
            compatibility.checkNetwork(getServer());
            if (joint) Hosts.install(this);
            loadSettings();
            budget = new Budget();
            if (!network) {
                getLogger().info("网络保护已按配置关闭。");
                return;
            }
            for (String name : CONFLICTS) {
                if (getServer().getPluginManager().getPlugin(name) != null) {
                    conflict = name;
                    getLogger().severe("检测到 " + name + "，本插件网络保护未接入。请移除重叠的反矿透插件后重启。");
                    return;
                }
            }
            enableNetwork();
        } catch (Exception | LinkageError failure) {
            Throwable cause = failure;
            while (cause.getCause() != null && cause != cause.getCause()) cause = cause.getCause();
            getLogger().severe("启动失败，网络保护未启用。"
                    + cause.getClass().getSimpleName() + " " + cause.getMessage());
            if (joint || !storageChecked) {
                getLogger().severe("联合保护启动失败，正在停止服务器。请检查核心、启动设置和备份。");
                ((CraftServer) getServer()).getServer().close();
            }
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void loadSettings() throws IOException, InvalidConfigurationException {
        saveDefaultConfig();
        var config = new YamlConfiguration();
        config.load(new File(getDataFolder(), "config.yml"));
        if (config.contains("enabled") && !config.isBoolean("enabled")) {
            throw new IllegalArgumentException("enabled 必须为 true 或 false");
        }
        network = config.getBoolean("enabled", true);
        if (config.contains("worlds")) worlds = readWorlds(config);
        ores = new Ores(this);
    }

    private static Set<String> readWorlds(YamlConfiguration config) {
        if (!config.isList("worlds")) {
            throw new IllegalArgumentException("worlds 需要使用列表，例如 [all]");
        }
        Set<String> ids = Set.copyOf(config.getStringList("worlds"));
        if (ids.size() == 1 && ids.contains("all")) return ids;
        if (ids.isEmpty() || ids.stream().anyMatch(id -> !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))) {
            throw new IllegalArgumentException(
                    "worlds 请使用 [all] 或完整维度 ID 列表，例如 ['minecraft:overworld']。");
        }
        return ids;
    }

    private void enableNetwork() {
        mask = ores.mask("minecraft:overworld");
        shapes = new AABB[mask.length][];
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            shapes[Block.getId(state)] = occlusionShape(state);
        }
        Projection.checkCodec();
        // 必须早于 PLAY。其他插件的加入监听器已经可以发送区块。
        ChannelInitializeListenerHolder.addListener(HOOK,
                channel -> channel.pipeline().addBefore("packet_handler", HANDLER, new View(this)));
        listening = true;
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("网络拦截器已注册，等待玩家接入。" + ores.description);
    }

    // PASS 可直接穿过，非空包围盒需要精测。其余状态用 null 表示整格遮挡。
    private static AABB[] occlusionShape(BlockState state) {
        var block = state.getBlock();
        if (state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.GLASS)
                || state.is(Blocks.GLASS_PANE) || block instanceof StainedGlassBlock
                || block instanceof StainedGlassPaneBlock) return PASS;
        if (block instanceof FenceGateBlock && state.getValue(FenceGateBlock.OPEN)) return PASS;

        if (block instanceof SlabBlock || block instanceof StairBlock || block instanceof FenceBlock
                || block instanceof FenceGateBlock || block instanceof TrapDoorBlock
                || block instanceof DoorBlock) {
            var boxes = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs();
            if (!boxes.isEmpty()) return boxes.toArray(AABB[]::new);
        }
        return null;
    }

    private boolean selected(String id) {
        return worlds.contains("all") || worlds.contains(id);
    }

    boolean protects(String id) {
        return listening && selected(id) && !paperWorlds.contains(id);
    }

    @EventHandler
    public void init(WorldInitEvent event) {
        var level = ((CraftWorld) event.getWorld()).getHandle();
        String id = dimensionId(level.dimension());
        if (!selected(id) || !listening) return;
        if (level.paperConfig().anticheat.antiXray.enabled) {
            paperWorlds.add(id);
            getLogger().warning(id + " 已开启 Paper Anti-Xray，跳过本插件的网络隐藏。请关闭该世界的"
                    + " anticheat.anti-xray.enabled 后重启。");
        } else {
            paperWorlds.remove(id);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) {
        CraftPlayer player = (CraftPlayer) event.getPlayer();
        Channel channel = player.getHandle().connection.connection.channel;
        if (!(channel.pipeline().get(HANDLER) instanceof View view)
                || view.plugin != this || view.closed) {
            errors.increment();
            player.kickPlayer("SAX 未接入此连接，请重新连接并检查插件冲突。");
            return;
        }
        sessions.put(player.getUniqueId(), view);
        watch(player, view, channel);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(PlayerPostRespawnEvent event) {
        var player = (CraftPlayer) event.getPlayer();
        var view = sessions.get(player.getUniqueId());
        var channel = player.getHandle().connection.connection.channel;
        if (view != null && !view.closed && channel.pipeline().get(HANDLER) == view) {
            watch(player, view, channel);
        }
    }

    private void watch(CraftPlayer player, View view, Channel channel) {
        // 重生可以复用连接，但实体调度器可能已更换。只让最新的任务更新眼位。
        Object token = new Object();
        view.ticker = token;
        player.getScheduler().runAtFixedRate(this, task -> {
            if (view.closed || view.ticker != token) {
                task.cancel();
                return;
            }
            Location eye = player.getEyeLocation();
            repairMissingColumn(player, view, channel, eye);
            try {
                var dimension = player.getHandle().level().dimension();
                view.tick(eye.getX(), eye.getY(), eye.getZ(), dimensionId(dimension));
            } catch (RuntimeException | LinkageError failure) {
                errors.increment();
                task.cancel();
                getLogger().log(Level.SEVERE, "可见性任务异常，已中止对应连接", failure);
                channel.close();
            }
        }, null, 1, 1);
    }

    private static void repairMissingColumn(CraftPlayer player, View view, Channel channel, Location eye) {
        var handle = player.getHandle();
        if (!view.protecting || (handle.tickCount & 7) != 0 || !channel.isWritable()) return;
        var level = handle.level();
        if (!view.dimension.equals(dimensionId(level.dimension()))) return;

        // 核心的已发送列表仅在本次玩家回调中使用，不能跨线程保留。
        long previous = view.gap;
        view.gap = Long.MIN_VALUE;
        var loader = handle.moonrise$getChunkLoader();
        if (loader == null) return;
        var sent = loader.getSentChunksRaw();
        if (sent.size() <= view.columns.size()) return;

        int eyeX = eye.getBlockX() >> 4, eyeZ = eye.getBlockZ() >> 4;
        int nearest = Integer.MAX_VALUE, chunkX = 0, chunkZ = 0;
        for (var it = sent.iterator(); it.hasNext(); ) {
            long packed = it.nextLong();
            int x = (int) packed, z = (int) (packed >> 32);
            int dx = eyeX - x, dz = eyeZ - z;
            int distance = dx * dx + dz * dz;
            if (distance >= nearest || view.columns.containsKey(View.key(x, z))) continue;
            if (!Bukkit.isOwnedByCurrentRegion(eye.getWorld(), x, z)) continue;
            nearest = distance;
            chunkX = x;
            chunkZ = z;
            if (distance == 0) break;
        }
        if (nearest == Integer.MAX_VALUE) return;

        // 发包可能仍在排队。连续两次缺同一列才补发，且不触发区块加载。
        view.gap = View.key(chunkX, chunkZ);
        if (view.gap == Long.MIN_VALUE || view.gap != previous || view.columns.containsKey(previous)) return;
        view.gap = Long.MIN_VALUE;
        var chunk = level.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk != null) {
            handle.connection.send(new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getChunkSource().getLightEngine(), null, null));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        var block = event.getBlockPlaced();
        Block ore = ores.enabled.get(block.getType().getKey().getKey());
        if (ore == null) return;
        int id = Block.getId(ore.defaultBlockState());
        if (mask[id] == 0) return;
        var player = (CraftPlayer) event.getPlayer();
        String dimension = dimensionId(player.getHandle().level().dimension());
        for (View view : sessions.values()) {
            view.placed(dimension, block.getX(), block.getY(), block.getZ(), id);
        }
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        // 返回配置阶段并不一定断开连接。保留管道保护，新登录包负责清空旧视图。
        var player = (CraftPlayer) event.getPlayer();
        var handler = player.getHandle().connection.connection.channel.pipeline().get(HANDLER);
        if (handler instanceof View view) sessions.remove(player.getUniqueId(), view);
        else sessions.computeIfPresent(player.getUniqueId(), (id, view) -> view.closed ? null : view);
    }

    @Override
    public void onDisable() {
        if (listening) ChannelInitializeListenerHolder.removeListener(HOOK);
        listening = false;
        for (View v : sessions.values()) v.close();
        sessions.clear();
        Hosts.live.clear();
    }

    record Key(String dimension, int x, int z) {}

    static final class Shared {
        final Column column;
        int refs;

        Shared(Column column) {
            this.column = column;
        }

        boolean matches(byte[] raw, int low, int sections, int[] hosts) {
            return column.hosts == hosts && column.minimum == low
                    && column.slices.length == sections && Arrays.equals(column.raw, raw);
        }

        // 查表和加引用之间，最后一个持有者可能已经卸载该列，不能复活零引用条目。
        synchronized boolean retain() {
            if (refs <= 0) return false;
            refs++;
            return true;
        }
    }

    Shared acquire(Key key, byte[] raw, int low, int sections) {
        int[] hosts = Hosts.live.get(key);
        Shared old = cache.get(key);
        // 列的原始字节和宿主快照都不能变。解析时不持锁，只有引用计数需要互斥。
        long start = System.nanoTime();
        boolean match = old != null && old.matches(raw, low, sections, hosts);
        compareNs.add(System.nanoTime() - start);
        if (match && old.retain()) {
            hits.increment();
            return old;
        }
        Shared fresh = new Shared(new Column(raw, low, ores.mask(key.dimension()), hosts, sections));
        builds.increment();
        fresh.refs = 1;
        cache.put(key, fresh);
        return fresh;
    }

    void release(Key key, Shared shared) {
        synchronized (shared) {
            if (--shared.refs == 0) cache.remove(key, shared);
        }
    }

    private String generation(boolean detail) {
        try {
            return (String)
                    Class.forName("sax.gen.Kernel", false, null)
                            .getMethod(detail ? "status" : "observation")
                            .invoke(null);
        } catch (ClassNotFoundException absent) {
            return detail ? "ABSENT" : "独立网络模式，私有生成未启用。新图可按说明启用联合模式。";
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return detail ? "UNKNOWN" : "无法确认生成状态。请恢复同一版本的插件与生成组件后重启。";
        }
    }

    private void status(CommandSender sender, boolean detail) {
        sendCoreStatus(sender, detail);
        var active = new ArrayList<String>();
        var skippedByPaper = new ArrayList<String>();
        for (var world : getServer().getWorlds()) {
            var level = ((CraftWorld) world).getHandle();
            String id = dimensionId(level.dimension());
            boolean protectedWorld = protects(id);
            boolean paper = paperWorlds.contains(id);
            if (protectedWorld) active.add(id);
            if (paper) skippedByPaper.add(id);
            if (detail) {
                String state = protectedWorld ? "ACTIVE" : paper ? "CONFLICT_PAPER" : "EXCLUDED";
                sender.sendMessage("SAX_WORLD " + id + " Y=" + world.getMinHeight()
                        + ".." + (world.getMaxHeight() - 1) + " " + state);
            }
        }

        int live = 0, covered = 0;
        for (var view : sessions.values()) {
            var context = view.ctx;
            if (context == null || view.closed || !context.channel().isActive()) continue;
            live++;
            if (view.protecting) covered++;
        }
        int players = getServer().getOnlinePlayers().size();
        if (detail) {
            sender.sendMessage("SAX_VIEW attached=" + live + "/" + players
                    + " masks=" + projected + " restores=" + restored + " errors=" + errors
                    + " targets=" + ores.enabled.keySet());
            sender.sendMessage("SAX_GEN " + generation(true) + " snapshots=" + Hosts.live.size());
            return;
        }
        sender.sendMessage(networkStatus(!active.isEmpty(), live, covered, players));
        if (errors.sum() != 0) sender.sendMessage("曾出现投影错误，请查看控制台 SAX projection failed 记录。");
        String range = active.isEmpty() ? "无" : String.join("、", active);
        sender.sendMessage("网络范围为 " + range + "。目标为" + ores.description);
        if (!skippedByPaper.isEmpty()) {
            sender.sendMessage("已跳过 Paper Anti-Xray 冲突世界 " + String.join("、", skippedByPaper)
                    + "。请关闭其 anticheat.anti-xray.enabled 后重启。");
        }
        sender.sendMessage(generation(false));
        if (joint) {
            sender.sendMessage("私有生成仅限新生成区块的四类钻石和两类远古残骸。targets 只控制网络隐藏。");
            sender.sendMessage("有可靠记录时优先使用原宿主和地质背景。青金石仍按原版生成。");
        }
    }

    private void sendCoreStatus(CommandSender sender, boolean detail) {
        var info = ServerBuildInfo.buildInfo();
        String core = info.brandName() + " " + info.buildNumber().orElse(-1);
        boolean known = compatibility.tested(info);
        if (detail) {
            sender.sendMessage("SAX_CORE " + core + " MC=" + info.minecraftVersionId()
                    + (known ? " SUPPORTED" : " UNVERIFIED"));
        } else {
            sender.sendMessage("SummerAntiXray " + getPluginMeta().getVersion()
                    + " · 射线=" + rules.label() + " · " + core + " · MC " + info.minecraftVersionId());
        }
        if (!known) sender.sendMessage("此构建未独立验收，请先在副本上检查接入、首包与动态恢复。");
    }

    private String networkStatus(boolean hasWorld, int live, int covered, int players) {
        if (!network) return "网络保护已关闭。需要时设置 enabled: true 后重启。";
        if (conflict != null) return "网络未接入。请移除重叠插件 " + conflict + " 后重启。";
        if (!hasWorld) return "没有匹配的已加载世界，请核对 worlds 和冲突提示。";
        if (players == 0) return "网络待接入，当前无在线玩家。加入后再查。";
        if (live != players) return "网络仅接入 " + live + "/" + players + " 人，请检查控制台冲突提示并重连。";
        return "网络已接入 " + live + "/" + players + " 人，保护范围内 " + covered + " 人。"
                + (projected.sum() == 0 ? "尚未观察到整块投影。" : "本次启动已产生整块投影。");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equals("sax")) {
            status(sender, true);
            sender.sendMessage(ProjectionStats.summary(this));
            return true;
        }
        String action = args.length == 0 ? "" : args[0];
        if (action.equalsIgnoreCase("why") || action.equalsIgnoreCase("inspect")) {
            Diagnostics.point(this, sender, args);
        } else if (action.equalsIgnoreCase("update")) {
            rules.update(sender, args);
        } else if (args.length == 1 && action.equalsIgnoreCase("status")) {
            status(sender, false);
        } else {
            sender.sendMessage("/sax status 查看保护范围。/sax why <玩家> <x> <y> <z> 诊断矿物。"
                    + "/sax inspect 对准方块跟踪 30 秒，也可指定玩家和坐标。/saxstats"
                    + " 查看详细诊断。配置修改后重启生效。");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (!cmd.getName().equals("sax") || !sender.hasPermission("summerantixray.admin"))
            return List.of();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return List.of("status", "inspect", "why").stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("why")
                || args[0].equalsIgnoreCase("inspect"))) return null;
        return List.of();
    }
}
