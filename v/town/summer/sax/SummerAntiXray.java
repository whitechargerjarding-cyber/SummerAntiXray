package town.summer.sax;

import town.summer.bootstrap.SummerPlugin;

import static town.summer.sax.Compatibility.dimensionId;
import static town.summer.sax.ProjectionStats.*;

import io.netty.channel.Channel;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.network.ChannelInitializeListenerHolder;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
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
import org.bukkit.entity.Player;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;

public final class SummerAntiXray implements SummerPlugin.Network, Listener {
    final JavaPlugin owner;

    public SummerAntiXray(JavaPlugin owner) {
        this.owner = owner;
    }

    private static final net.kyori.adventure.key.Key HOOK =
            net.kyori.adventure.key.Key.key("summerantixray", "projection");
    private static final String HANDLER = "summer_ax";
    private static final List<String> CONFLICTS =
            List.of("NekoAntiXray", "RayTraceAntiXray", "Orebfuscator", "AntiXray");

    private Compatibility compatibility;
    private boolean joint;
    private boolean network;
    CavePackets cavePackets;
    private MiningWatch mining;
    private MiningCases cases;
    private MiningReplay replay;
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

    @Override
    public void onLoad(Properties profile, boolean joint) {
        compatibility = Compatibility.read(profile);
        this.joint = joint;
        if (joint) compatibility.checkGeneration(owner.getServer());
    }

    @Override
    public void onEnable() {
        try {
            compatibility.checkNetwork(owner.getServer());
            if (joint) Hosts.install(owner);
            loadSettings();
            try {
                var store = new MiningCases(owner);
                store.load();
                cases = store;
                replay = new MiningReplay(owner);
                owner.getServer().getPluginManager().registerEvents(replay, owner);
            } catch (IOException | RuntimeException ex) {
                owner.getLogger().log(Level.SEVERE, "采矿案件不可用，请检查数据目录。", ex);
            }
            budget = new Budget();
            if (!network) {
                owner.getLogger().info("网络保护已按配置关闭。");
                return;
            }
            for (String name : CONFLICTS) {
                if (owner.getServer().getPluginManager().getPlugin(name) != null) {
                    conflict = name;
                    owner.getLogger().severe("检测到 " + name + "，本插件网络保护未接入。请移除重叠的反矿透插件后重启。");
                    return;
                }
            }
            enableNetwork();
            if (cases != null) {
                mining = new MiningWatch(this, joint);
                owner.getServer().getPluginManager().registerEvents(mining, owner);
            }
        } catch (Exception | LinkageError failure) {
            Throwable cause = failure;
            while (cause.getCause() != null && cause != cause.getCause()) cause = cause.getCause();
            owner.getLogger().severe("启动失败，网络保护未启用。"
                    + cause.getClass().getSimpleName() + " " + cause.getMessage());
            if (joint) {
                owner.getLogger().severe("联合保护启动失败，正在停止服务器。请检查核心、启动设置和备份。");
                ((CraftServer) owner.getServer()).getServer().close();
            }
            owner.getServer().getPluginManager().disablePlugin(owner);
        }
    }

    private void loadSettings() throws IOException, InvalidConfigurationException {
        owner.saveDefaultConfig();
        var config = new YamlConfiguration();
        config.load(new File(owner.getDataFolder(), "config.yml"));
        if (config.contains("enabled") && !config.isBoolean("enabled")) {
            throw new IllegalArgumentException("enabled 必须为 true 或 false");
        }
        network = config.getBoolean("enabled", true);
        if (network && config.getBoolean("cave-mask", false)) {
            try {
                cavePackets = new CavePackets();
            } catch (NoSuchMethodException | LinkageError unsupported) {
                owner.getLogger().warning("缺少洞穴遮蔽所需的数据包接口，保留矿石保护。" + unsupported.getMessage());
            }
        }
        if (config.contains("worlds")) worlds = readWorlds(config);
        ores = new Ores(owner);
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
        owner.getServer().getPluginManager().registerEvents(this, owner);
        owner.getLogger().info("网络拦截器已注册，等待玩家接入。" + ores.description);
    }

    // 草丛的选择框能被准星选中，但不是实心墙。按注册名列举，避免放行树叶、草方块或未知方块。
    private static final Set<String> THIN_PLANTS = Set.of(
            "short_grass", "tall_grass", "fern", "large_fern", "vine", "cave_vines",
            "cave_vines_plant", "seagrass", "tall_seagrass");

    // PASS 可直接穿过，非空包围盒需要精测。其余状态用 null 表示整格遮挡。
    private static AABB[] occlusionShape(BlockState state) {
        var block = state.getBlock();
        if (state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.GLASS)
                || state.is(Blocks.GLASS_PANE) || block instanceof StainedGlassBlock
                || block instanceof StainedGlassPaneBlock) return PASS;
        var key = BuiltInRegistries.BLOCK.getKey(block);
        if (key != null && "minecraft".equals(key.getNamespace()) && THIN_PLANTS.contains(key.getPath()))
            return PASS;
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
            owner.getLogger().warning(id + " 已开启 Paper Anti-Xray，跳过本插件的网络隐藏。请关闭该世界的"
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
        if (mining != null) view.history = mining.attach(player.getUniqueId());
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
        player.getScheduler().runAtFixedRate(owner, task -> {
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
                owner.getLogger().log(Level.SEVERE, "可见性任务异常，已中止对应连接", failure);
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
        var channel = player.getHandle().connection.connection.channel;
        var id = player.getUniqueId();
        View view = sessions.get(id);
        // 断线时 Netty 往往已移除 handler。核对原通道，避免漏存历史或误删新连接。
        if (view != null && view.ctx != null && view.ctx.channel() == channel && sessions.remove(id, view)) {
            if (mining != null) mining.detach(id, player.getName(), view.history);
        }
    }

    @Override
    public void onDisable() {
        if (replay != null) replay.clear();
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
        boolean match = old != null && old.column.matches(raw, low, sections, hosts);
        compareNs.add(System.nanoTime() - start);
        if (match && old.retain()) {
            hits.increment();
            return old;
        }
        var column = new Column(raw, low, ores.mask(key.dimension()), hosts, sections, true, () -> {
            Shared ready = cache.get(key);
            return ready != null && ready != old ? ready.column : null;
        });
        Shared fresh = new Shared(column);
        builds.increment();
        fresh.refs = 1;
        // 首包可能在多条连接上并发编码。不要等待其他 Netty 线程，也不要覆盖已完成的同一快照。
        Shared winner = cache.putIfAbsent(key, fresh);
        if (winner == null) return fresh;
        // 同一个段数组只会来自已核对整份原包和宿主记录的快照。
        if (winner != old
                && (winner.column.slices == column.slices || winner.column.matches(raw, low, sections, hosts))
                && winner.retain()) {
            concurrentBuilds.increment();
            return winner;
        }
        // 不同的投影不能混用。即使另一条连接抢先替换，本次仍可安全持有自己的列。
        cache.replace(key, winner, fresh);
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
        for (var world : owner.getServer().getWorlds()) {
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
        int players = owner.getServer().getOnlinePlayers().size();
        if (detail) {
            sender.sendMessage("SAX_VIEW attached=" + live + "/" + players
                    + " masks=" + projected + " restores=" + restored + " errors=" + errors
                    + " targets=" + ores.enabled.keySet());
            if (cavePackets != null)
                sender.sendMessage("SAX_CAVES initial=" + CaveView.initial + " hide=" + CaveView.hides
                        + " reveal=" + CaveView.reveals + " packets=" + CaveView.packets + " passes=" + CaveView.passes
                        + " planes=" + CaveView.checks + " us=" + CaveView.time.sum() / 1000);
            sender.sendMessage("SAX_GEN " + generation(true) + " snapshots=" + Hosts.live.size());
            return;
        }
        sender.sendMessage(networkStatus(!active.isEmpty(), live, covered, players));
        if (cavePackets != null && active.contains("minecraft:overworld"))
            sender.sendMessage("洞穴遮蔽实验已启用。仅处理主世界 Y<16 的部分无光空气，当前接入 "
                    + sessions.values().stream().filter(v -> v.caves != null && !v.closed).count() + " 人。");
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
            sender.sendMessage("SummerAntiXray " + owner.getPluginMeta().getVersion()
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
        if (action.equalsIgnoreCase("replay")) {
            if (replay == null) sender.sendMessage("采矿回放尚未就绪，请检查案件目录。");
            else replay.command(sender,args,mining,cases);
            return true;
        }
        if (action.equalsIgnoreCase("case") || action.equalsIgnoreCase("trail")) {
            if (cases == null) sender.sendMessage("挖矿审核尚未就绪。");
            else if (!sender.hasPermission("summerantixray.review")) sender.sendMessage("缺少案件审核权限。");
            else if (action.equalsIgnoreCase("case")) cases.command(sender, args, mining);
            else if (mining == null) sender.sendMessage("网络保护未接入，采矿观察未运行。");
            else {
                Player p = args.length == 2 ? owner.getServer().getPlayerExact(args[1]) : null;
                if (p == null) sender.sendMessage("/sax trail <在线玩家>");
                else sender.sendMessage(mining.report(p.getUniqueId()));
            }
            return true;
        }
        if (action.equalsIgnoreCase("why") || action.equalsIgnoreCase("inspect")) {
            Diagnostics.point(this, sender, args);
        } else if (action.equalsIgnoreCase("lens")) {
            ProjectionLens.show(this, sender, args);
        } else if (action.equalsIgnoreCase("update")) {
            rules.update(sender, args);
        } else if (args.length == 1 && action.equalsIgnoreCase("doctor")) {
            status(sender, false);
            if (!listening) {
                sender.sendMessage("拦截器未注册，跳过编码自检。");
            } else {
                try {
                    int count = Doctor.verify(ores);
                    sender.sendMessage("编码自检通过，" + count + " 个矿石状态和 4 个普通方块。"
                            + "仅检查内存样本，实际下发请用 /sax inspect。");
                } catch (RuntimeException | LinkageError e) {
                    sender.sendMessage("编码自检失败，请检查核心与插件版本。详情见控制台。");
                    owner.getLogger().log(Level.WARNING, "SAX doctor", e);
                }
            }
        } else if (args.length == 1 && action.equalsIgnoreCase("status")) {
            status(sender, false);
            if (mining != null) sender.sendMessage("挖矿观察中，参考格 " + mining.references()
                    + "，人工确认回收" + (cases.reclaim ? "开启" : "关闭") + "。/sax case");
            else sender.sendMessage(cases == null ? "采矿案件不可用，请检查日志。" : "采矿观察未运行，已有案件仍生效。/sax case");
        } else {
            sender.sendMessage("/sax status 查看保护范围。/sax doctor 自检。/sax lens [玩家] [Y] 对比矿层。/sax why <玩家> <x> <y> <z> 诊断矿物。"
                    + "/sax inspect 对准方块跟踪 30 秒，也可指定玩家和坐标。/saxstats"
                    + " 查看详细诊断。配置修改后重启生效。");
            if (MiningReplay.allowed(sender))
                sender.sendMessage("/sax trail <玩家> 查看采矿。/sax replay <玩家或案号> 回放。/sax case 审核。");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (!cmd.getName().equals("sax") || !sender.hasPermission("summerantixray.admin"))
            return List.of();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> options = MiningReplay.allowed(sender)
                    ? List.of("status","doctor","lens","inspect","why","trail","case","replay")
                    : List.of("status","doctor","lens","inspect","why");
            return options.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("replay") && MiningReplay.allowed(sender)) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return MiningReplay.CONTROLS.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("why")
                || args[0].equalsIgnoreCase("lens") || args[0].equalsIgnoreCase("inspect"))) return null;
        return List.of();
    }
}
