package town.summer.sax;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/** Only live holds and unsettled receipts need to stay in memory. */
final class MiningCases implements Listener {
    private static final Set<String> PRODUCTS = Set.of(
            "COAL", "DIAMOND", "EMERALD", "LAPIS_LAZULI", "REDSTONE", "QUARTZ",
            "RAW_IRON", "RAW_COPPER", "RAW_GOLD", "ANCIENT_DEBRIS",
            "GOLD_NUGGET", "IRON_NUGGET", "COPPER_NUGGET", "GOLD_INGOT", "IRON_INGOT",
            "COPPER_INGOT", "NETHERITE_SCRAP", "NETHERITE_INGOT", "NETHERITE_BLOCK",
            "COAL_BLOCK", "DIAMOND_BLOCK", "EMERALD_BLOCK", "REDSTONE_BLOCK", "LAPIS_BLOCK",
            "QUARTZ_BLOCK", "RAW_IRON_BLOCK", "RAW_COPPER_BLOCK", "RAW_GOLD_BLOCK",
            "IRON_BLOCK", "GOLD_BLOCK", "COPPER_BLOCK");
    private enum State { ISSUING, HOLD, CONFIRMED, PENDING, APPLYING, DONE, REVIEW, RELEASED }

    private record Case(UUID player, String name, String id, long until, String digest,
                        int amount, String evidence, String replay, State state) {
        Case with(State next) {
            return new Case(player, name, id, until, digest, amount, evidence, replay, next);
        }
        boolean restricted() {
            return state != State.RELEASED && state != State.ISSUING && until > System.currentTimeMillis();
        }
        boolean active() {
            return restricted() || state == State.PENDING || state == State.REVIEW || state == State.APPLYING;
        }
        String deadline() {
            return Instant.ofEpochMilli(until).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm z"));
        }
        Component message() {
            return Component.text((state == State.HOLD || state == State.ISSUING ? "采矿异常，等待管理员复核。尚未认定作弊。" : "管理员已确认采矿违规。")
                    + "\n临时限制至 " + deadline() + "\n案号 " + id
                    + "\n可在服外联系管理员，提供案号申诉。误判或证据不足将提前解除。");
        }
    }

    private final Map<UUID, Case> active = new ConcurrentHashMap<>();
    private final JavaPlugin plugin;
    private final Path folder;
    private final NamespacedKey receipt;
    private final Set<String> unreadable = new HashSet<>();
    final boolean reclaim;

    MiningCases(JavaPlugin plugin) {
        this.plugin = plugin;
        receipt = new NamespacedKey(plugin, "mineral_receipt");
        folder = plugin.getDataFolder().toPath().resolve("cases");
        reclaim = plugin.getConfig().getBoolean("reclaim-minerals", false);
    }

    void load() throws IOException {
        Files.createDirectories(folder);
        try (var files = Files.newDirectoryStream(folder, "*.case")) {
            for (Path f : files) try {
                Properties p = new Properties();
                try (var in = Files.newInputStream(f)) { p.load(in); }
                Case c = new Case(UUID.fromString(p.getProperty("player")), p.getProperty("name"),
                        UUID.fromString(p.getProperty("id")).toString(), Long.parseLong(p.getProperty("until")),
                        p.getProperty("digest"), Integer.parseInt(p.getProperty("amount")),
                        p.getProperty("evidence"), p.getProperty("replay",""), State.valueOf(p.getProperty("state")));
                if (!f.equals(path(c))) throw new IOException("案件身份不符");
                Objects.requireNonNull(c.evidence);
                Objects.requireNonNull(c.name);
                Objects.requireNonNull(c.digest);
                if (c.active()) active.put(c.player, c);
            } catch (IOException | RuntimeException failure) {
                unreadable.add(f.getFileName().toString());
                plugin.getLogger().severe("跳过损坏案件，不覆盖原件，请人工核对 " + f.getFileName());
            }
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    private Path path(Case c) { return folder.resolve(c.player + ".case"); }

    ReplayClip replay(String id) {
        for (Case c : active.values()) {
            if (c.active() && c.id.equalsIgnoreCase(id)) return ReplayClip.decode(c.player,c.name,c.replay);
        }
        return null;
    }

    private boolean save(Case c) {
        Properties p = new Properties();
        p.setProperty("player", c.player.toString());
        p.setProperty("name", c.name);
        p.setProperty("id", c.id);
        p.setProperty("until", Long.toString(c.until));
        p.setProperty("amount", Integer.toString(c.amount));
        p.setProperty("digest", c.digest);
        p.setProperty("evidence", c.evidence);
        if (!c.replay.isEmpty()) p.setProperty("replay", c.replay);
        p.setProperty("state", c.state.name());
        try {
            Path tmp = folder.resolve(c.player + ".tmp");
            try (FileOutputStream stream = new FileOutputStream(tmp.toFile())) {
                p.store(stream, null);
                stream.getFD().sync();
            }
            Files.move(tmp, path(c), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            active.put(c.player, c);
            plugin.getLogger().info("采矿案 " + c.id + " " + c.name + " " + c.state + " 矿物 " + c.amount);
            return true;
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "采矿案写入失败 " + c.id, e);
            return false;
        }
    }

    /** Inventory 0..35 and offhand 40. Preserve any custom components, containers and equipment. */
    private record Inventory(String digest, int count, BitSet slots, String manifest) {
        static Inventory read(Player player) {
            MessageDigest md;
            try { md = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
            int amount = 0;
            StringJoiner manifest = new StringJoiner(", ");
            BitSet slots = new BitSet(41);
            for (int i = 0; i <= 40; i++) {
                if (i >= 36 && i < 40) continue;
                ItemStack item = player.getInventory().getItem(i);
                if (item == null || item.getType().isAir() || item.hasItemMeta()) continue;
                String type = item.getType().name();
                if (!type.endsWith("_ORE") && !PRODUCTS.contains(type)) continue;
                slots.set(i);
                manifest.add(i + " " + type + "×" + item.getAmount());
                md.update((byte)i);
                md.update(item.serializeAsBytes());
                amount += item.getAmount();
            }
            return new Inventory(HexFormat.of().formatHex(md.digest()), amount, slots, manifest.toString());
        }
    }

    // Entity scheduler owns the inventory. A quit confirms that another plugin didn't cancel the kick.
    private void hold(Player p, String moderator, MiningWatch watch) {
        if (!p.isOnline()) return;
        UUID id = p.getUniqueId();
        Case prior = active.get(id);
        if (unreadable.contains(id + ".case")) return;
        if (prior != null && (prior.restricted() || prior.state == State.PENDING || prior.state == State.ISSUING
                || prior.state == State.APPLYING || prior.state == State.REVIEW)) return;
        Inventory inv = Inventory.read(p);
        String evidence = "人工临封 " + moderator + "\n" + watch.report(id);
        var clip = watch.latest(id, p.getName());
        if (clip == null) {
            clip = watch.previous(id);
            if (clip != null) evidence += "\n回放为上次挖掘片段，本次连接暂无记录。";
        }
        Case c = new Case(id, p.getName(), UUID.randomUUID().toString(),
                System.currentTimeMillis() + Duration.ofHours(24).toMillis(),
                reclaim ? inv.digest : "-", inv.count, evidence + "\n背包 " + inv.manifest,
                clip == null ? "" : clip.encode(), State.ISSUING);
        if (!save(c)) return;
        p.kick(c.message());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void cancelled(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        UUID id = event.getPlayer().getUniqueId();
        Case c = active.get(id);
        if (c != null && c.state == State.ISSUING && active.remove(id, c))
            plugin.getLogger().warning("踢出被取消，不执行处罚 " + c.id);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        Case c = active.get(p.getUniqueId());
        if (c != null && c.state == State.ISSUING && !save(c.with(State.HOLD))) active.remove(c.player, c);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(AsyncPlayerPreLoginEvent event) {
        Case c = active.get(event.getUniqueId());
        if (c != null && c.restricted() && event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED)
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, c.message());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void join(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        Case c = active.get(p.getUniqueId());
        if (c == null) return;
        synchronized (c) {
            if (active.get(c.player) != c) return;
            if (c.restricted()) {
                p.kick(c.message());
                return;
            }
            if (c.state == State.APPLYING) {
                String stored = p.getPersistentDataContainer().get(receipt, PersistentDataType.STRING);
                save(c.with(c.id.equals(stored) ? State.DONE : State.REVIEW));
                return;
            }
            if (c.state != State.PENDING) return;
            Inventory now = Inventory.read(p);
            boolean match = reclaim && now.count == c.amount && now.digest.equals(c.digest);
            if (!save(c.with(match ? State.APPLYING : State.REVIEW))) {
                p.kick(Component.text("案件存储异常，未扣除物品。请联系管理员 " + c.id));
                return;
            }
            if (!match) return;
            for (int i = now.slots.nextSetBit(0); i >= 0; i = now.slots.nextSetBit(i + 1))
                p.getInventory().setItem(i, null);
            p.getPersistentDataContainer().set(receipt, PersistentDataType.STRING, c.id);
            p.saveData();
            p.sendMessage("管理员已确认违规，回收矿物 " + now.count + " 件。案号 " + c.id);
        }
    }

    void command(CommandSender sender, String[] args, MiningWatch watch) {
        if (args.length == 1) {
            sender.sendMessage("/sax case hold <在线玩家>  临时限制24小时并记录背包，不扣矿。");
            sender.sendMessage("/sax case show|confirm|release <案号>  确认不延长限制。");
            if (reclaim) sender.sendMessage("确认后将回收临封时全部普通矿产，含合法所得。先用 show 核对。");
            if (!unreadable.isEmpty()) sender.sendMessage("有 " + unreadable.size() + " 份损坏案卷未生效，请核对日志。");
            active.values().stream().filter(c -> c.restricted() || c.state == State.REVIEW
                    || c.state == State.PENDING || c.state == State.APPLYING)
                    .limit(20).forEach(c -> sender.sendMessage(c.name + " " + c.id + " " + label(c.state)));
            return;
        }
        if (args.length != 3) {
            sender.sendMessage("用 /sax case 查看用法。");
            return;
        }
        if (args[1].equalsIgnoreCase("hold")) {
            if (watch == null) { sender.sendMessage("采矿观察未启动，不能新建案件。"); return; }
            Player p = plugin.getServer().getPlayerExact(args[2]);
            if (p == null) { sender.sendMessage("目标不在线。"); return; }
            String moderator = sender.getName();
            p.getScheduler().run(plugin, t -> hold(p, moderator, watch), null);
            sender.sendMessage("已提交。请用 /sax case 核对案号与执行结果。");
            return;
        }
        Case c = active.values().stream().filter(it -> it.id.equals(args[2])).findFirst().orElse(null);
        if (c == null || !c.active()) { sender.sendMessage("找不到活动案件。"); return; }
        if (args[1].equalsIgnoreCase("show")) {
            sender.sendMessage(c.name + " · " + label(c.state) + " · " + c.amount + " 件矿物 · " + c.deadline()
                    + (c.state == State.HOLD && collect(c) ? "\n确认将回收全部普通矿产，含合法所得。" : "")
                    + (c.replay.isEmpty() ? "" : "\n回放 /sax replay " + c.id) + "\n" + c.evidence);
            return;
        }
        synchronized (c) {
            if (active.get(c.player) != c) { sender.sendMessage("案件已更新，请重新核对。"); return; }
            decide(sender, args[1], c);
        }
    }

    private boolean collect(Case c) {
        return reclaim && c.amount > 0 && !c.digest.equals("-");
    }

    private void decide(CommandSender sender, String action, Case c) {
        State next;
        if (action.equalsIgnoreCase("release") && (c.restricted() || c.state == State.REVIEW || c.state == State.PENDING)) {
            next = State.RELEASED;
        } else if (action.equalsIgnoreCase("confirm") && c.state == State.HOLD && c.restricted()) {
            next = collect(c) ? State.PENDING : State.CONFIRMED;
        } else {
            sender.sendMessage("操作无效、已处理或已到期。不会重复扣除。");
            return;
        }
        if (save(c.with(next))) {
            sender.sendMessage(label(next) + " · " + c.id);
            plugin.getLogger().info("审核人 " + sender.getName() + " · " + c.id + " " + next);
        } else sender.sendMessage("保存失败，请检查控制台。");
    }

    private static String label(State s) {
        return switch (s) {
            case ISSUING -> "正在断开连接";
            case HOLD -> "等待审核";
            case PENDING -> "确认违规，限制到期后首次入服核对并回收";
            case CONFIRMED -> "确认违规，不回收";
            case RELEASED -> "已解除，取消未执行回收";
            case DONE -> "已回收";
            case APPLYING -> "等待重登校验回执，不再扣除";
            case REVIEW -> "待人工核对，禁止自动重扣";
        };
    }
}
