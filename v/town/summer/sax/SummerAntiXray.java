package town.summer.sax;

import io.netty.channel.Channel;
import io.papermc.paper.network.ChannelInitializeListenerHolder;

import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import org.bukkit.Location;
import org.bukkit.command.*;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

public final class SummerAntiXray extends JavaPlugin implements Listener {
    static final LongAdder reusedColumns = new LongAdder(),
            reviews = new LongAdder(),
            rehides = new LongAdder(),
            updates = new LongAdder();
    static final LongAdder skipped = new LongAdder(),
            scanned = new LongAdder(),
            hits = new LongAdder(),
            builds = new LongAdder(),
            projected = new LongAdder(),
            rays = new LongAdder(),
            visits = new LongAdder(),
            restored = new LongAdder(),
            decodeNs = new LongAdder(),
            traceNs = new LongAdder(),
            errors = new LongAdder(),
            stale = new LongAdder(),
            blocked = new LongAdder(),
            changes = new LongAdder(),
            same = new LongAdder();
    static final LongAdder compareNs = new LongAdder(),
            encodeNs = new LongAdder(),
            retained = new LongAdder(),
            effects = new LongAdder(),
            queueNs = new LongAdder(),
            writes = new LongAdder(),
            slow = new LongAdder(),
            prepares = new LongAdder();
    static final java.util.concurrent.atomic.LongAccumulator
            peakDecode = new java.util.concurrent.atomic.LongAccumulator(Long::max, 0),
            maxQueue = new java.util.concurrent.atomic.LongAccumulator(Long::max, 0),
            maxWait = new java.util.concurrent.atomic.LongAccumulator(Long::max, 0);
    static final LongAdder slabs = new LongAdder(), coneSkips = new LongAdder();
    static final LongAdder stateReads = new LongAdder(), shadowSkips = new LongAdder();
    static final LongAdder openingChecks = new LongAdder(), openingHits = new LongAdder();
    private static final net.kyori.adventure.key.Key HOOK =
            net.kyori.adventure.key.Key.key("summerantixray", "projection");
    private volatile boolean listening;
    final Rules rules = new Rules(this);
    static final LongAdder faceSkips = new LongAdder();
    Budget budget;
    static final AABB[] PASS = new AABB[0];
    final Map<UUID, View> sessions = new ConcurrentHashMap<>();
    final ConcurrentMap<Key, Shared> cache = new ConcurrentHashMap<>();
    Ores ores;
    int[] mask;
    AABB[][] shapes;

    record Key(String dimension, int x, int z) {}

    static final class Shared {
        final Column column;
        int refs;

        Shared(Column col) {
            column = col;
        }
    }

    Shared acquire(Key key, byte[] raw, int low, int sections) {
        int[] hosts = Hosts.live.get(key);
        Shared old = cache.get(key);
        // No chunk lock around parsing. Publication compares immutable bytes, not just their hash.
        long start = System.nanoTime();
        boolean match =
                old != null
                        && old.column.hosts == hosts
                        && old.column.minimum == low
                        && old.column.slices.length == sections
                        && Arrays.equals(old.column.raw, raw);
        compareNs.add(System.nanoTime() - start);
        if (match) {
            synchronized (old) {
                if (old.refs > 0) {
                    old.refs++;
                    hits.increment();
                    return old;
                }
            }
        }
        Shared fresh = new Shared(new Column(raw, low, ores.mask(key.dimension()), hosts, sections));
        builds.increment();
        fresh.refs = 1;
        cache.put(key, fresh);
        return fresh;
    }

    void release(Key key, Shared v) {
        synchronized (v) {
            if (--v.refs == 0) cache.remove(key, v);
        }
    }

    private Compatibility compatibility;

    private Set<String> worlds = Set.of("all");
    private final Set<String> paperWorlds = ConcurrentHashMap.newKeySet();
    private boolean joint, network;
    private String conflict;

    private boolean selected(String id) {
        return worlds.contains("all") || worlds.contains(id);
    }

    boolean protects(String id) {
        return listening && selected(id) && !paperWorlds.contains(id);
    }

    @EventHandler
    public void init(org.bukkit.event.world.WorldInitEvent event) {
        var level = ((org.bukkit.craftbukkit.CraftWorld) event.getWorld()).getHandle();
        String id = level.dimension().identifier().toString();
        if (!selected(id) || !listening) return;
        if (level.paperConfig().anticheat.antiXray.enabled) {
            paperWorlds.add(id);
            getLogger()
                    .warning(
                            id
                                    + " 已开启 Paper Anti-Xray，跳过本插件的网络隐藏。请关闭该世界的"
                                    + " anticheat.anti-xray.enabled 后重启。");
        } else paperWorlds.remove(id);
    }

    private boolean generationReady() throws Exception {
        // Resolve the world's actual storage root, including server command-line overrides.
        var server = ((org.bukkit.craftbukkit.CraftServer) getServer()).getServer();
        var dir =
                server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                        .toAbsolutePath()
                        .normalize();
        try {
            var kernel = Class.forName("sax.gen.Kernel", false, null);
            if (!java.nio.file.Files.isSameFile(
                    dir, java.nio.file.Path.of(System.getProperty("sax.world"))))
                throw new IllegalStateException("实际世界目录与生成凭据不一致，请检查 level-name 和启动脚本。");
            if (!getPluginMeta().getVersion().equals(kernel.getMethod("version").invoke(null)))
                throw new IllegalStateException("生成组件未初始化或版本不匹配。请同步更新三个 JAR。");
            return true;
        } catch (ClassNotFoundException absent) {
            if (java.nio.file.Files.exists(dir.resolve(".sax-id"))
                    || java.nio.file.Files.exists(dir.resolve(".summer-world"))
                    || java.nio.file.Files.exists(
                            dir.resolveSibling(dir.getFileName() + ".sax-key"))
                    || Boolean.getBoolean("sax.hosts"))
                throw new IllegalStateException("该世界已使用私有生成。请恢复原 Agent 启动参数和匹配的世界凭据。");
            return false;
        }
    }

    private boolean storageChecked;

    @Override
    public void onLoad() {
        // Before enablePlugin takes the plugin manager monitor. Canvas needs that
        // monitor on its shutdown thread, even before any worlds have loaded.
        try {
            compatibility = Compatibility.read(this);
            joint = generationReady();
            if (joint) compatibility.checkGeneration(getServer());
            storageChecked = true;
        } catch (Exception | LinkageError failure) {
            getLogger().severe("无法安全确认世界生成状态，停止启动。" + failure.getMessage());
            var server = ((org.bukkit.craftbukkit.CraftServer) getServer()).getServer();
            if (!getServer().getWorlds().isEmpty()
                    || compatibility == null
                    || !compatibility.canCloseEarly()) {
                getServer().shutdown();
                return;
            }
            // Bukkit.shutdown() alone can still let loadLevel prepare forced chunks.
            server.close();
            // Purpur closes synchronously. Keep Canvas out of loadLevel until its
            // shutdown thread has completed. This is only a failed startup path.
            while (!server.hasFullyShutdown && server.shutdownThread != Thread.currentThread()) {
                var closing = server.shutdownThread;
                if (closing != null && !closing.isAlive()) break;
                java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
            }
        }
    }

    @Override
    public void onEnable() {
        try {
            if (!storageChecked) throw new IllegalStateException("未通过世界生成检查。");
            compatibility.checkNetwork(getServer());
            if (joint) Hosts.install(this);
            saveDefaultConfig();
            var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.load(new java.io.File(getDataFolder(), "config.yml"));
            if (config.contains("enabled") && !config.isBoolean("enabled"))
                throw new IllegalArgumentException("enabled 必须为 true 或 false");
            network = config.getBoolean("enabled", true);
            if (config.contains("worlds")) {
                if (!config.isList("worlds"))
                    throw new IllegalArgumentException("worlds 需要使用列表，例如 [all]");
                worlds = Set.copyOf(config.getStringList("worlds"));
                if (worlds.isEmpty()
                        || worlds.contains("all") && worlds.size() != 1
                        || worlds.stream()
                                .anyMatch(
                                        w ->
                                                !w.equals("all")
                                                        && !w.matches(
                                                                "[a-z0-9_.-]+:[a-z0-9_./-]+")))
                    throw new IllegalArgumentException(
                            "worlds 请使用 [all] 或完整维度 ID 列表，例如 ['minecraft:overworld']。");
            }
            ores = new Ores(this);
            budget = new Budget();
            if (!network) {
                getLogger().info("网络保护已按配置关闭。");
                return;
            }
            for (String name :
                    List.of("NekoAntiXray", "RayTraceAntiXray", "Orebfuscator", "AntiXray")) {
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
            getLogger()
                    .severe(
                            "启动失败，网络保护未启用。"
                                    + cause.getClass().getSimpleName()
                                    + " "
                                    + cause.getMessage());
            if (joint || !storageChecked) {
                getLogger().severe("联合保护启动失败，正在停止服务器。请检查核心、启动设置和备份。");
                ((org.bukkit.craftbukkit.CraftServer) getServer()).getServer().close();
            }
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void enableNetwork() {
        mask = ores.mask("minecraft:overworld");
        shapes = new AABB[mask.length][];
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int i = Block.getId(state);
            if (state.isAir()
                    || state.is(Blocks.WATER)
                    || state.is(Blocks.GLASS)
                    || state.is(Blocks.GLASS_PANE)
                    || state.getBlock() instanceof StainedGlassBlock
                    || state.getBlock() instanceof StainedGlassPaneBlock) {
                shapes[i] = PASS;
            } else if (state.getBlock() instanceof SlabBlock
                    || state.getBlock() instanceof StairBlock
                    || state.getBlock() instanceof FenceBlock
                    || state.getBlock() instanceof FenceGateBlock
                    || state.getBlock() instanceof TrapDoorBlock
                    || state.getBlock() instanceof DoorBlock) {
                if (state.getBlock() instanceof FenceGateBlock
                        && state.getValue(FenceGateBlock.OPEN)) {
                    shapes[i] = PASS;
                    continue;
                }
                var boxes =
                        state.getShape(
                                        net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                                        net.minecraft.core.BlockPos.ZERO)
                                .toAabbs();
                if (!boxes.isEmpty()) shapes[i] = boxes.toArray(AABB[]::new);
            }
        }
        Projection.checkCodec();
        // Install before PLAY. An earlier join listener can already send terrain.
        ChannelInitializeListenerHolder.addListener(
                HOOK,
                channel ->
                        channel.pipeline()
                                .addBefore("packet_handler", "summer_ax", new View(this)));
        listening = true;
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("网络拦截器已注册，等待玩家接入。" + ores.description);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) {
        CraftPlayer player = (CraftPlayer) event.getPlayer();
        Channel channel = player.getHandle().connection.connection.channel;
        if (!(channel.pipeline().get("summer_ax") instanceof View v)
                || v.plugin != this
                || v.closed) {
            errors.increment();
            player.kickPlayer("SAX 未接入此连接，请重新连接并检查插件冲突。");
            return;
        }
        sessions.put(player.getUniqueId(), v);
        watch(player, v, channel);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(com.destroystokyo.paper.event.player.PlayerPostRespawnEvent event) {
        var player = (CraftPlayer) event.getPlayer();
        var v = sessions.get(player.getUniqueId());
        var channel = player.getHandle().connection.connection.channel;
        if (v != null && !v.closed && channel.pipeline().get("summer_ax") == v)
            watch(player, v, channel);
    }

    private void watch(CraftPlayer player, View v, Channel channel) {
        // Death can retire the old entity scheduler without closing its network channel.
        // On cores that keep it alive, the previous callback retires on its next tick.
        Object token = new Object();
        v.ticker = token;
        player.getScheduler()
                .runAtFixedRate(
                        this,
                        task -> {
                            if (v.closed || v.ticker != token) {
                                task.cancel();
                                return;
                            }
                            Location eye = player.getEyeLocation();
                            // The loader owns this set on the player's tick. Never retain it or
                            // read foreign regions. Repair only a confirmed missing projection,
                            // nearest first, through the ordinary outgoing packet path.
                            var handle = player.getHandle();
                            var level = handle.level();
                            if (v.protecting
                                    && (handle.tickCount & 7) == 0
                                    && channel.isWritable()
                                    && v.dimension.equals(
                                            level.dimension().identifier().toString())) {
                                long prior = v.gap;
                                v.gap = Long.MIN_VALUE;
                                var loader = handle.moonrise$getChunkLoader();
                                if (loader != null
                                        && loader.getSentChunksRaw().size() > v.columns.size()) {
                                    int cx = eye.getBlockX() >> 4, cz = eye.getBlockZ() >> 4;
                                    int best = Integer.MAX_VALUE, bx = 0, bz = 0;
                                    for (var it = loader.getSentChunksRaw().iterator();
                                            it.hasNext(); ) {
                                        long k = it.nextLong();
                                        int x = (int) k, z = (int) (k >> 32);
                                        int d = (cx - x) * (cx - x) + (cz - z) * (cz - z);
                                        if (d >= best
                                                || v.columns.containsKey(View.key(x, z))
                                                || !org.bukkit.Bukkit.isOwnedByCurrentRegion(
                                                        eye.getWorld(), x, z)) continue;
                                        best = d;
                                        bx = x;
                                        bz = z;
                                        if (d == 0) break;
                                    }
                                    if (best != Integer.MAX_VALUE) v.gap = View.key(bx, bz);
                                    if (v.gap != Long.MIN_VALUE
                                            && prior == v.gap
                                            && !v.columns.containsKey(prior)) {
                                        v.gap = Long.MIN_VALUE;
                                        var chunk = level.getChunkIfLoaded(bx, bz);
                                        if (chunk != null)
                                            handle.connection.send(
                                                    new net.minecraft.network.protocol.game
                                                            .ClientboundLevelChunkWithLightPacket(
                                                            chunk,
                                                            level.getChunkSource().getLightEngine(),
                                                            null,
                                                            null));
                                    }
                                }
                            }
                            try {
                                v.tick(
                                        eye.getX(),
                                        eye.getY(),
                                        eye.getZ(),
                                        player.getHandle()
                                                .level()
                                                .dimension()
                                                .identifier()
                                                .toString());
                            } catch (RuntimeException | LinkageError failure) {
                                errors.increment();
                                task.cancel();
                                getLogger()
                                        .log(
                                                java.util.logging.Level.SEVERE,
                                                "可见性任务异常，已中止对应连接",
                                                failure);
                                channel.close();
                            }
                        },
                        null,
                        1,
                        1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(org.bukkit.event.block.BlockPlaceEvent e) {
        var b = e.getBlockPlaced();
        Block ore = ores.enabled.get(b.getType().getKey().getKey());
        if (ore == null) return;
        int id = Block.getId(ore.defaultBlockState());
        if (mask[id] == 0) return;
        var dim =
                ((CraftPlayer) e.getPlayer())
                        .getHandle()
                        .level()
                        .dimension()
                        .identifier()
                        .toString();
        for (View v : sessions.values()) v.placed(dim, b.getX(), b.getY(), b.getZ(), id);
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) {
        // PLAY can return to configuration without closing the channel. Keep the guard
        // until Netty removes it. The next login resets all old disclosures.
        var player = (CraftPlayer) e.getPlayer();
        var view = player.getHandle().connection.connection.channel.pipeline().get("summer_ax");
        if (view instanceof View v) sessions.remove(player.getUniqueId(), v);
        else sessions.computeIfPresent(player.getUniqueId(), (id, v) -> v.closed ? null : v);
    }

    @Override
    public void onDisable() {
        if (listening) ChannelInitializeListenerHolder.removeListener(HOOK);
        listening = false;
        for (View v : sessions.values()) v.close();
        sessions.clear();
        Hosts.live.clear();
    }

    private String generation(boolean detail) {
        try {
            return (String)
                    Class.forName("sax.gen.Kernel", false, null)
                            .getMethod(detail ? "status" : "observation")
                            .invoke(null);
        } catch (ClassNotFoundException absent) {
            return detail ? "ABSENT" : "独立网络模式，私有生成未启用。新图可按说明加载 SaxGen。";
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return detail ? "UNKNOWN" : "无法确认生成状态。请恢复同一版本的三个 JAR 后重启。";
        }
    }

    private void status(CommandSender sender, boolean detail) {
        var info = io.papermc.paper.ServerBuildInfo.buildInfo();
        int build = info.buildNumber().orElse(-1);
        String core = info.brandName();
        boolean known = compatibility.tested(info);
        if (detail)
            sender.sendMessage(
                    "SAX_CORE "
                            + core
                            + " "
                            + build
                            + " MC="
                            + info.minecraftVersionId()
                            + " "
                            + (known ? "SUPPORTED" : "UNVERIFIED"));
        else
            sender.sendMessage(
                    "SummerAntiXray "
                            + getPluginMeta().getVersion()
                            + " · 射线="
                            + rules.label()
                            + " · "
                            + core
                            + " "
                            + build
                            + " · MC "
                            + info.minecraftVersionId());
        if (!known) sender.sendMessage("此构建未独立验收，请先在副本上检查接入、首包与动态恢复。");
        var active = new ArrayList<String>();
        var skippedByPaper = new ArrayList<String>();
        for (var world : getServer().getWorlds()) {
            var level = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
            String id = level.dimension().identifier().toString();
            if (protects(id)) active.add(id);
            if (paperWorlds.contains(id)) skippedByPaper.add(id);
            if (detail)
                sender.sendMessage(
                        "SAX_WORLD "
                                + id
                                + " Y="
                                + world.getMinHeight()
                                + ".."
                                + (world.getMaxHeight() - 1)
                                + (protects(id)
                                        ? " ACTIVE"
                                        : paperWorlds.contains(id)
                                                ? " CONFLICT_PAPER"
                                                : " EXCLUDED"));
        }
        long live =
                sessions.values().stream()
                        .filter(v -> v.ctx != null && !v.closed && v.ctx.channel().isActive())
                        .count();
        int players = getServer().getOnlinePlayers().size();
        if (detail) {
            sender.sendMessage(
                    "SAX_VIEW attached="
                            + live
                            + "/"
                            + players
                            + " masks="
                            + projected
                            + " restores="
                            + restored
                            + " errors="
                            + errors
                            + " targets="
                            + ores.enabled.keySet());
            sender.sendMessage("SAX_GEN " + generation(true) + " snapshots=" + Hosts.live.size());
            return;
        }
        long covered =
                sessions.values().stream()
                        .filter(
                                v ->
                                        v.protecting
                                                && !v.closed
                                                && v.ctx != null
                                                && v.ctx.channel().isActive())
                        .count();
        if (!network) sender.sendMessage("网络保护已关闭。需要时设置 enabled: true 后重启。");
        else if (conflict != null) sender.sendMessage("网络未接入。请移除重叠插件 " + conflict + " 后重启。");
        else if (active.isEmpty()) sender.sendMessage("没有匹配的已加载世界，请核对 worlds 和冲突提示。");
        else if (players == 0) sender.sendMessage("网络待接入，当前无在线玩家。加入后再查。");
        else if (live != players)
            sender.sendMessage("网络仅接入 " + live + "/" + players + " 人，请检查控制台冲突提示并重连。");
        else
            sender.sendMessage(
                    "网络已接入 "
                            + live
                            + "/"
                            + players
                            + " 人，保护范围内 "
                            + covered
                            + " 人。"
                            + (projected.sum() == 0 ? "尚未观察到整块投影。" : "本次启动已产生整块投影。"));
        if (errors.sum() != 0) sender.sendMessage("曾出现投影错误，请查看控制台 SAX projection failed 记录。");
        sender.sendMessage(
                "网络范围为 "
                        + (active.isEmpty() ? "无" : String.join("、", active))
                        + "。目标为"
                        + ores.description);
        if (!skippedByPaper.isEmpty())
            sender.sendMessage(
                    "已跳过 Paper Anti-Xray 冲突世界 "
                            + String.join("、", skippedByPaper)
                            + "。请关闭其 anticheat.anti-xray.enabled 后重启。");
        sender.sendMessage(generation(false));
        if (joint) {
            sender.sendMessage("私有生成仅限新生成区块的四类钻石和两类远古残骸。targets 只控制网络隐藏。");
            sender.sendMessage("有可靠记录时优先使用原宿主和地质背景。青金石仍按原版生成。");
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equals("sax")) {
            if (args.length > 0 && args[0].equalsIgnoreCase("why"))
                Diagnostics.why(this, sender, args);
            else if (args.length > 0 && args[0].equalsIgnoreCase("update"))
                rules.update(sender, args);
            else if (args.length == 1 && args[0].equalsIgnoreCase("status")) status(sender, false);
            else
                sender.sendMessage(
                        "/sax status 查看保护范围。/sax why <玩家> <x> <y> <z> 诊断矿物。/saxstats"
                                + " 查看详细诊断。配置修改后重启生效。");
            return true;
        }
        status(sender, true);
        Diagnostics.stats(this, sender);
        return true;
    }
}
