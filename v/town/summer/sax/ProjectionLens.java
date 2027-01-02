package town.summer.sax;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.UUID;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.*;

/** 管理员按需查看一个连接的水平切片。只在该连接的事件循环取样，排版回到查看者的实体线程。 */
final class ProjectionLens {
    private static final int WIDTH = 13, HEIGHT = 7;
    private static final int[] NEAR_EYE = {0, -1, 1, -2, 2};
    private static final long LAYER_COOLDOWN_NS = 400_000_000L;
    private static final int UNKNOWN_CELL = -1, ROCK_CELL = -2, OPEN_CELL = -3;
    private static final String USAGE = "/sax lens [在线玩家] [Y]";
    private static final TextColor ROCK = TextColor.color(0x717d90);
    private static final TextColor OPEN = TextColor.color(0x293a4c);
    private static final TextColor VISIBLE = TextColor.color(0x54edc4);
    private static final TextColor HIDDEN = TextColor.color(0xffb442);
    private static final Component UNKNOWN =
            text("■", LIGHT_PURPLE).hoverEvent(text("本连接缺少这一格的区块数据"));
    private static final Component SOLID = text("■", ROCK);
    private static final Component GAP = text("■", OPEN);

    private ProjectionLens() {}

    static void show(SummerAntiXray plugin, CommandSender sender, String[] args) {
        if (!(sender instanceof Player admin)) {
            sender.sendMessage("请在游戏内使用 " + USAGE + "。");
            return;
        }
        if (args.length > 3) {
            admin.sendMessage(USAGE);
            return;
        }
        Integer layer;
        try {
            layer = args.length == 3 ? Integer.valueOf(args[2]) : null;
        } catch (NumberFormatException ex) {
            admin.sendMessage("Y 必须是整数。" + USAGE);
            return;
        }
        Player target = args.length == 1 ? admin : plugin.owner.getServer().getPlayerExact(args[1]);
        if (!Diagnostics.allowed(admin, target)) {
            admin.sendMessage("找不到这名在线玩家。");
            return;
        }
        UUID id = target.getUniqueId();
        View requester = plugin.sessions.get(admin.getUniqueId());
        View view = plugin.sessions.get(id);
        if (requester == null || requester.closed || view == null || view.closed || view.ctx == null) {
            admin.sendMessage("网络保护尚未接入，请用 /sax status 检查。");
            return;
        }
        long request = System.nanoTime();
        if (requester.lastLens != 0 && request - requester.lastLens < LAYER_COOLDOWN_NS) {
            admin.sendMessage("请稍候再切层。");
            return;
        }
        requester.lastLens = request;
        var session = new Diagnostics.Request(id, view);
        view.ctx.executor().execute(() -> {
            if (requester.closed || requester.lastLens != request) return;
            Snapshot shot = session.current() ? capture(view, layer) : null;
            if (!plugin.owner.isEnabled()) return;
            admin.getScheduler().run(plugin.owner, task -> {
                if (requester.closed || requester.lastLens != request
                        || plugin.sessions.get(admin.getUniqueId()) != requester
                        || !Diagnostics.allowed(admin, target)) return;
                if (shot == null || !session.current()) {
                    admin.sendMessage("目标连接或世界已变化，请重新查看。");
                    return;
                }
                admin.sendMessage(shot.render(target.getName()));
            }, null);
        });
    }

    static Snapshot capture(View view, Integer layer) {
        if (!view.protecting) return new Snapshot("当前世界未启用网络保护。");
        View.Eye eye = view.latest;
        if (eye == null) return new Snapshot("尚无玩家眼位，请稍后再查。");
        int low = view.low, top = low + view.sectionCount * 16 - 1;
        if (layer != null && (layer < low || layer > top))
            return new Snapshot("当前世界的 Y 范围是 " + low + " 到 " + top + "。");
        int x = (int) Math.floor(eye.x()), z = (int) Math.floor(eye.z());
        int start = layer != null ? layer : Math.clamp((int) Math.floor(eye.y()), low, top);
        // 预取最多四列，层数固定，不沿矿脉扩展。
        Tracked[] columns = new Tracked[4];
        int west = (x - WIDTH / 2) >> 4, north = (z - HEIGHT / 2) >> 4;
        for (int k = 0; k < columns.length; k++)
            columns[k] = view.columns.get(View.key(west + k % 2, north + k / 2));

        Snapshot choice = null;
        for (int offset : NEAR_EYE) {
            int y = start + offset;
            if (y < low || y > top) continue;
            int[] ids = new int[WIDTH * HEIGHT];
            int[] output = new int[ids.length];
            int hidden = 0, visible = 0, unknown = 0;
            for (int i = 0; i < ids.length; i++) {
                int bx = x + i % WIDTH - WIDTH / 2, bz = z + i / WIDTH - HEIGHT / 2;
                Tracked c = columns[((bx >> 4) - west) + 2 * ((bz >> 4) - north)];
                int index = c == null ? -1 : c.index(bx, y, bz);
                int id = index < 0 ? -1 : c.get(index);
                if (id < 0) {
                    ids[i] = UNKNOWN_CELL;
                    unknown++;
                } else if (view.caves != null && view.caves.hidden(c, index)) {
                    ids[i] = id;
                    output[i] = CaveMask.filler(y);
                } else if (view.mask[id] == 0) {
                    // 同形状普通编辑可能不记入快照。只区分全遮挡和非全遮挡。
                    ids[i] = view.plugin.shapes[id] == null ? ROCK_CELL : OPEN_CELL;
                } else {
                    ids[i] = id;
                    output[i] = c.disclosed.contains(index)
                            ? id : Hosts.cover(c.records, index, id, view.mask[id]);
                    if (id == output[i]) visible++;
                    else hidden++;
                }
            }
            if (choice == null || visible + hidden > choice.visible + choice.hidden)
                choice = new Snapshot(null, x, y, z, low, top, ids, output, visible, hidden, unknown);
            if (layer != null) break;
        }
        return choice;
    }

    record Snapshot(String error, int x, int y, int z, int low, int top, int[] ids, int[] output,
                    int visible, int hidden, int unknown) {
        Snapshot(String error) {
            this(error, 0, 0, 0, 0, 0, null, null, 0, 0, 0);
        }

        Component render(String player) {
            if (error != null) return text(error);
            var chat = text().append(text(player + "  Y=" + y, WHITE))
                    .append(text("   矿位  →  投影", GRAY))
                    .append(text("   北 ↑", DARK_GRAY));
            for (int row = 0; row < HEIGHT; row++) {
                chat.appendNewline();
                for (int side = 0; side < 2; side++) {
                    if (side == 1) chat.append(text("   │   ", DARK_GRAY));
                    for (int i = row * WIDTH; i < (row + 1) * WIDTH; i++) {
                        Component cell = cell(player, i, side == 1);
                        if (i == ids.length / 2) cell = cell.decorate(TextDecoration.UNDERLINED);
                        chat.append(cell);
                    }
                }
            }
            chat.appendNewline().append(text("隐藏 " + hidden, HIDDEN))
                    .append(text("  公开 " + visible, VISIBLE));
            if (unknown > 0) chat.append(text("  未知 " + unknown, LIGHT_PURPLE));
            if (y > low) chat.append(layer(player, "  [下]", y - 1));
            chat.append(layer(player, "  [刷新]", y));
            if (y < top) chat.append(layer(player, "  [上]", y + 1));
            return chat.build().compact();
        }

        private Component cell(String player, int i, boolean projected) {
            int id = ids[i];
            if (id == UNKNOWN_CELL) return UNKNOWN;
            if (id == ROCK_CELL) return SOLID;
            if (id == OPEN_CELL) return GAP;
            int bx = x + i % WIDTH - WIDTH / 2, bz = z + i / WIDTH - HEIGHT / 2;
            String pos = bx + " " + y + " " + bz;
            if (id != output[i] && CaveMask.air(id)) {
                return text("■", projected ? ROCK : OPEN)
                        .hoverEvent(text(pos + "  洞穴遮蔽", WHITE).appendNewline()
                                .append(material(id)).append(text(" → ", GRAY)).append(material(output[i])));
            }
            boolean masked = id != output[i];
            var label = text(pos, WHITE).appendNewline().append(material(id))
                    .append(text(" → ", GRAY)).append(material(output[i]))
                    .appendNewline().append(text("点击填入单点检查命令", GRAY));
            return text("■", masked ? (projected ? ROCK : HIDDEN) : VISIBLE)
                    .hoverEvent(label).clickEvent(ClickEvent.suggestCommand("/sax inspect " + player + " " + pos));
        }
    }

    private static Component material(int id) {
        String key = BuiltInRegistries.BLOCK.getKey(Block.stateById(id).getBlock()).getPath();
        return Component.translatable("block.minecraft." + key);
    }

    private static Component layer(String name, String label, int y) {
        return text(label, AQUA).clickEvent(ClickEvent.runCommand("/sax lens " + name + " " + y));
    }
}
