package town.summer.sax;

import static town.summer.sax.SummerAntiXray.*;

import net.minecraft.world.level.block.Block;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** One point, one connection. Never reads a world, touches a sweep cursor or sends a block. */
final class Diagnostics {
    static void why(SummerAntiXray plugin, CommandSender sender, String[] args) {
        int x, y, z;
        try {
            if (args.length != 5) throw new NumberFormatException();
            x = Integer.parseInt(args[2]);
            y = Integer.parseInt(args[3]);
            z = Integer.parseInt(args[4]);
        } catch (NumberFormatException e) {
            sender.sendMessage("/sax why <在线玩家> <方块X> <Y> <Z>");
            return;
        }
        Player player = plugin.getServer().getPlayerExact(args[1]);
        View view = player == null ? null : plugin.sessions.get(player.getUniqueId());
        if (view == null || view.closed || view.ctx == null) {
            sender.sendMessage("目标离线或网络保护未接入。");
            return;
        }
        var id = player.getUniqueId();
        view.ctx
                .executor()
                .execute(
                        () -> {
                            String info =
                                    plugin.sessions.get(id) == view && !view.closed
                                            ? explain(view, x, y, z)
                                            : "连接已发生变化，请重查。";
                            String text =
                                    "SAX_WHY "
                                            + args[1]
                                            + " ("
                                            + x
                                            + ", "
                                            + y
                                            + ", "
                                            + z
                                            + ") "
                                            + info;
                            if (!plugin.isEnabled()) return;
                            if (sender instanceof Player p) {
                                p.getScheduler().run(plugin, t -> p.sendMessage(text), null);
                            } else plugin.getLogger().info(text);
                        });
        if (!(sender instanceof Player)) sender.sendMessage("诊断结果见服务端日志。");
    }

    private static String explain(View v, int x, int y, int z) {
        if (!v.protecting) return "当前世界未启用网络保护。";
        Tracked c = v.columns.get(View.key(x >> 4, z >> 4));
        if (c == null) return "连接未追踪该列，可能未下发或已卸载。";
        Column column = c.shared.column;
        if (y < column.minimum || y >= column.minimum + 16 * column.slices.length) return "超出世界高度。";
        int i = c.index(x, y, z);
        int id = c.get(i);
        if (id < 0) return "缺少区块快照。";
        int mask = v.plugin.ores.mask(v.dimension)[id];
        if (mask == 0) return "非保护目标，普通方块原样通过。快照不跟踪同遮挡形状的普通替换。";
        int shown = c.disclosed.contains(i) ? id : Hosts.cover(c.records, i, id, mask);
        String states = "快照=" + Block.stateById(id) + " 插件投影=" + Block.stateById(shown);
        var eye = v.latest;
        if (eye == null) return states + " 尚无眼位。";
        if (Math.max(Math.max(Math.abs(x - eye.x()), Math.abs(z - eye.z())), Math.abs(y - eye.y()))
                > 256) return states + " 超出单点诊断范围。";
        Sight probe = new Sight(v, false);
        probe.diagnostic = true;
        probe.begin(eye);
        boolean sealed = probe.sealed(x, y, z);
        boolean visible = !sealed && probe.visible(x, y, z);
        String reason = visible ? "通视" : probe.missing ? "路径快照不全" : sealed ? "六面封闭" : "采样不通";
        String blocker = visible || probe.firstBlock == null ? "" : " 首个采样阻挡=" + probe.firstBlock;
        return states
                + " 眼位="
                + eye
                + " 当前复算="
                + reason
                + blocker
                + " 待办="
                + v.pending
                + (eye != v.latest ? " 眼位已变化，请重查" : "");
    }

    static void stats(SummerAntiXray plugin, CommandSender sender) {
        sender.sendMessage(
                "SAX_STATS cache="
                        + plugin.cache.size()
                        + " builds="
                        + builds
                        + " hits="
                        + hits
                        + " skip="
                        + skipped
                        + " scan="
                        + scanned
                        + " masks="
                        + projected
                        + " changes="
                        + changes
                        + " same="
                        + same
                        + " visits="
                        + visits
                        + " sealed="
                        + blocked
                        + " reused="
                        + reusedColumns
                        + " reviews="
                        + reviews
                        + " rehides="
                        + rehides
                        + " updates="
                        + updates
                        + " groupSkips="
                        + slabs
                        + " faceSkips="
                        + faceSkips
                        + " coneSkips="
                        + coneSkips
                        + " reads="
                        + stateReads
                        + " shadowSkips="
                        + shadowSkips
                        + " rays="
                        + rays
                        + " restores="
                        + restored
                        + " stale="
                        + stale
                        + " errors="
                        + errors
                        + " decodeNs="
                        + decodeNs
                        + " traceNs="
                        + traceNs
                        + " openingChecks="
                        + openingChecks
                        + " openingHits="
                        + openingHits
                        + " users="
                        + plugin.sessions.size()
                        + " compareNs="
                        + compareNs
                        + " encodeNs="
                        + encodeNs
                        + " retained="
                        + retained
                        + " effects="
                        + effects
                        + " peakDecode="
                        + peakDecode
                        + " slow="
                        + slow
                        + " writes="
                        + writes
                        + " queueNs="
                        + queueNs
                        + " maxQueue="
                        + maxQueue
                        + " over="
                        + plugin.budget.over
                        + " deferred="
                        + plugin.budget.deferred
                        + " peakBudget="
                        + plugin.budget.maxSpent
                        + " maxWait="
                        + maxWait
                        + " prepares="
                        + prepares
                        + " pending="
                        + plugin.sessions.values().stream().mapToInt(v -> v.pending).sum());
    }
}
