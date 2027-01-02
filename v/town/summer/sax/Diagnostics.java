package town.summer.sax;

import net.minecraft.world.level.block.Block;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.UUID;

/** 准星选点归玩家区域线程，查询和跟踪归目标连接的 Netty 线程。诊断不会触发补发。 */
final class Diagnostics {
    private static final int REACH = 6;
    private static final int MAX_PROBE_DISTANCE = 256;

    private Diagnostics() {}

    // 命令发起、连接取样和管理员收图分属不同回调。
    record Request(UUID id, View view, Object ticker, long world) {
        Request(UUID id, View view) {
            this(id, view, view.ticker, view.worldEpoch);
        }

        boolean current() {
            return !view.closed && view.plugin.sessions.get(id) == view
                    && view.ticker == ticker && view.worldEpoch == world;
        }
    }

    static boolean allowed(Player admin, Player target) {
        return admin.isOnline() && admin.hasPermission("summerantixray.admin")
                && target != null && admin.canSee(target);
    }

    static void point(SummerAntiXray plugin, CommandSender sender, String[] args) {
        boolean inspect = args[0].equalsIgnoreCase("inspect");
        if (inspect && args.length == 1 && sender instanceof Player player) {
            player.getScheduler().run(plugin.owner, task -> aim(plugin, player), null);
            return;
        }

        String usage = "/sax " + args[0] + " <在线玩家> <方块X> <Y> <Z>";
        if (args.length != 5) {
            sender.sendMessage(usage);
            return;
        }
        int x, y, z;
        try {
            x = Integer.parseInt(args[2]);
            y = Integer.parseInt(args[3]);
            z = Integer.parseInt(args[4]);
        } catch (NumberFormatException invalidCoordinate) {
            sender.sendMessage(usage);
            return;
        }
        Player target = plugin.owner.getServer().getPlayerExact(args[1]);
        query(plugin, sender, target, x, y, z, inspect);
    }

    private static void aim(SummerAntiXray plugin, Player player) {
        var eye = player.getEyeLocation();
        var world = eye.getWorld();
        // 原版计算碰撞形状时可能查询相邻方块，多检查一格，避免跨区域或加载新区块。
        int margin = REACH + 1;
        for (int x = (eye.getBlockX() - margin) >> 4; x <= (eye.getBlockX() + margin) >> 4; x++) {
            for (int z = (eye.getBlockZ() - margin) >> 4; z <= (eye.getBlockZ() + margin) >> 4; z++) {
                if (!Bukkit.isOwnedByCurrentRegion(world, x, z) || !world.isChunkLoaded(x, z)) {
                    player.sendMessage("附近区块未就绪，请用 /sax inspect <玩家> <x> <y> <z>。");
                    return;
                }
            }
        }
        var block = player.getTargetBlockExact(REACH);
        if (block == null) {
            player.sendMessage("请对准六格内的方块，或指定在线玩家和坐标。");
            return;
        }
        query(plugin, player, player, block.getX(), block.getY(), block.getZ(), true);
    }

    private static void query(SummerAntiXray plugin, CommandSender sender, Player target,
                              int x, int y, int z, boolean inspect) {
        if (sender instanceof Player admin && !allowed(admin, target)) {
            admin.sendMessage("找不到这名在线玩家。");
            return;
        }
        View view = target == null ? null : plugin.sessions.get(target.getUniqueId());
        if (view == null || view.closed || view.ctx == null) {
            sender.sendMessage("目标离线或网络保护未接入。");
            return;
        }

        var request = new Request(target.getUniqueId(), view);
        String prefix = (inspect ? "SAX_INSPECT " : "SAX_WHY ")
                + target.getName() + " (" + x + ", " + y + ", " + z + ") ";
        view.ctx.executor().execute(() -> {
            String result = request.current() ? describe(view, x, y, z, inspect) : null;
            if (!plugin.owner.isEnabled()) return;
            if (sender instanceof Player player) {
                player.getScheduler().run(plugin.owner, task -> {
                    if (!allowed(player, target)) return;
                    player.sendMessage(result != null && request.current()
                            ? prefix + result : "连接或世界已发生变化，请重查。");
                }, null);
            } else {
                plugin.owner.getLogger().info(result != null && request.current()
                        ? prefix + result : "连接或世界已发生变化，请重查。");
            }
        });
        if (!(sender instanceof Player)) sender.sendMessage("诊断结果见服务端日志。");
    }

    private static String describe(View view, int x, int y, int z, boolean inspect) {
        String result = explain(view, x, y, z);
        if (!view.protecting || y < view.low || y >= view.low + 16 * view.sectionCount)
            return result;
        BlockWatch watch = view.watch;
        if (watch != null && !watch.expired() && watch.matches(x, y, z))
            return result + watch.report();
        if (!inspect) return result;
        view.watch = new BlockWatch(x, y, z);
        return result + "。已跟踪此连接的这个位置 30 秒，重复查询看更新。出站结果不代表客户端已收到。";
    }

    private static String explain(View view, int x, int y, int z) {
        if (!view.protecting) return "当前世界未启用网络保护。";
        Tracked column = view.columns.get(View.key(x >> 4, z >> 4));
        if (column == null) return "连接未追踪该列，可能未下发或已卸载。";
        Column base = column.shared.column;
        if (y < base.minimum || y >= base.minimum + 16 * base.slices.length) return "超出世界高度。";

        int index = column.index(x, y, z);
        int id = column.get(index);
        if (id < 0) return "缺少区块快照。";
        int mask = view.plugin.ores.mask(view.dimension)[id];
        if (view.caves != null && CaveMask.air(id)) {
            boolean filled = view.caves.hidden(column, index);
            return "快照=" + Block.stateById(id) + " 插件投影="
                    + Block.stateById(filled ? CaveMask.filler(y) : id)
                    + (filled ? " 洞穴遮蔽" : " 空气原样通过");
        }
        if (mask == 0) return "非保护目标，普通方块原样通过。快照不跟踪同遮挡形状的普通替换。";
        int shown = column.disclosed.contains(index) ? id : Hosts.cover(column.records, index, id, mask);
        String states = "快照=" + Block.stateById(id) + " 插件投影=" + Block.stateById(shown);

        var eye = view.latest;
        if (eye == null) return states + " 尚无眼位。";
        if (Math.abs(x - eye.x()) > MAX_PROBE_DISTANCE
                || Math.abs(y - eye.y()) > MAX_PROBE_DISTANCE
                || Math.abs(z - eye.z()) > MAX_PROBE_DISTANCE) return states + " 超出单点诊断范围。";

        Sight probe = new Sight(view, false);
        probe.diagnostic = true;
        probe.begin(eye);
        boolean sealed = probe.sealed(x, y, z);
        boolean visible = !sealed && probe.visible(x, y, z);
        String reason;
        if (visible) reason = "通视";
        else if (probe.missing) reason = "路径快照不全";
        else reason = sealed ? "六面封闭" : "采样不通";

        String blocker = visible || probe.firstBlock == null ? "" : " 首个采样阻挡=" + probe.firstBlock;
        return states + " 眼位=" + eye + " 当前复算=" + reason + blocker + " 待办=" + view.pending
                + (eye != view.latest ? " 眼位已变化，请重查" : "");
    }
}
