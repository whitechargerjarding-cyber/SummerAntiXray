package town.summer.sax;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Color;
import org.bukkit.Particle;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import town.summer.sax.ReplayClip.Action;
import town.summer.sax.ReplayClip.Frame;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.*;

/** 查看者私有的采矿缩略图。每次打开使用固定片段，不追踪目标玩家。 */
final class MiningReplay implements Listener {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .withZone(ZoneId.systemDefault());
    static final List<String> CONTROLS = List.of("play","pause","prev","next","key","first","last",
            "jump","detail","rotate","stop");
    private final ConcurrentHashMap<UUID, Session> viewers = new ConcurrentHashMap<>();
    private final JavaPlugin plugin;

    MiningReplay(JavaPlugin plugin) { this.plugin = plugin; }

    @EventHandler
    public void quit(PlayerQuitEvent event) { viewers.remove(event.getPlayer().getUniqueId()); }
    void clear() { viewers.clear(); }

    static boolean allowed(CommandSender sender) {
        return sender.hasPermission("summerantixray.admin") && sender.hasPermission("summerantixray.review");
    }

    void command(CommandSender sender, String[] args, MiningWatch watch, MiningCases cases) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("请在游戏内用 /sax replay <玩家名或案号>。");
            return;
        }
        UUID viewer = p.getUniqueId();
        if (!allowed(p)) {
            viewers.remove(viewer);
            p.sendMessage("缺少采矿复核权限。");
            return;
        }
        if (args.length < 2 || args.length > 3) {
            p.sendMessage("/sax replay <玩家名或案号> · 同名控制词可用 /sax replay open <玩家名>");
            return;
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (CONTROLS.contains(action)) {
            Session s = viewers.get(viewer);
            if (s != null && (!s.world.equals(p.getWorld().getUID()) || s.idle())) {
                viewers.remove(viewer,s);
                s = null;
            }
            if (s == null || args.length == 3 && !action.equals("jump") && !s.token.equals(args[2])) {
                p.sendMessage("回放已结束或按钮过期，请重新打开。");
                return;
            }
            s.control(p,action,args);
            if (action.equals("stop")) viewers.remove(viewer,s);
            return;
        }
        if (args.length == 3 && !action.equals("open")) {
            p.sendMessage("/sax replay <玩家名或案号>");
            return;
        }
        String target = args[args.length-1];
        ReplayClip clip;
        String source;
        if (target.length() == 36) {
            try {
                clip = cases == null ? null : cases.replay(target);
            } catch (IllegalArgumentException malformed) {
                p.sendMessage("案卷回放格式错误，已停止读取。文字记录和处置状态不受影响。");
                return;
            }
            source = "案卷 " + target;
        } else {
            if (watch == null) {
                p.sendMessage("采矿观察未启用，可以按案号回放已有记录。");
                return;
            }
            Player online = plugin.getServer().getPlayerExact(target);
            clip = online == null ? watch.offline(target) : watch.latest(online.getUniqueId(),online.getName());
            source = online == null ? "离线缓存" : "在线快照";
            if (online != null && clip == null) {
                clip = watch.previous(online.getUniqueId());
                source = "上次挖掘片段，本次连接暂无记录";
            }
        }
        if (clip == null) {
            p.sendMessage("未找到可回放的片段。请核对玩家名或活动案号。旧案可能只有文字记录。");
            return;
        }

        Session s = new Session(clip,p.getWorld().getUID());
        viewers.put(viewer,s);
        p.sendMessage(text("采矿回放 · " + clip.name(), GOLD)
                .append(text("  " + source + "  " + clip.dimension(), GRAY)));
        p.sendMessage(text("挖掘", WHITE).append(text("  转向", GOLD)).append(text("  采矿", GREEN))
                .append(text("  公开", AQUA)).append(text("  重藏", LIGHT_PURPLE))
                .append(text("  蓝点为眼位与朝向", BLUE)));
        p.sendMessage("请面向空旷处。短间隔放慢，长停顿压缩。仅复核所记片段，公开不代表玩家注视。"
                + (clip.limited() ? "历史已截断。" : ""));
        s.controls(p);
        s.describe(p);
        p.getScheduler().runAtFixedRate(plugin, task -> {
            if (viewers.get(viewer) != s || !p.isOnline() || !allowed(p)
                    || !s.world.equals(p.getWorld().getUID()) || s.idle()) {
                viewers.remove(viewer,s);
                task.cancel();
                return;
            }
            s.tick(p);
        }, () -> viewers.remove(viewer,s), 1, 4);
    }

    private static final class Session {
        final UUID world;
        final String token = UUID.randomUUID().toString();
        final List<Frame> frames;
        int index, rotation;
        long touched = System.nanoTime(), nextAt;
        boolean playing;

        Session(ReplayClip clip, UUID world) {
            this.frames = clip.frames();
            this.world = world;
        }

        boolean idle() { return !playing && System.nanoTime() - touched > 60_000_000_000L; }

        private Component button(String label, String action) {
            return text("[" + label + "] ", AQUA)
                    .clickEvent(ClickEvent.runCommand("/sax replay " + action + " " + token));
        }

        void controls(Player p) {
            p.sendMessage(button("开头","first").append(button("上一步","prev")).append(button("播放","play"))
                    .append(button("暂停","pause")).append(button("下一步","next")).append(button("关键帧","key")));
            p.sendMessage(button("转90°","rotate").append(button("详情","detail"))
                    .append(button("结尾","last")).append(button("退出","stop")));
        }

        void control(Player p, String action, String[] args) {
            touched = System.nanoTime();
            switch(action) {
                case "stop" -> {
                    p.sendActionBar(text("已结束采矿回放", GRAY));
                    return;
                }
                case "play" -> {
                    if (index == frames.size()-1) index = 0;
                    playing = frames.size() > 1;
                    schedule();
                    return;
                }
                case "pause", "detail" -> {}
                case "rotate" -> rotation = (rotation+1) % 4;
                case "prev" -> index = Math.max(0,index-1);
                case "next" -> index = Math.min(frames.size()-1,index+1);
                case "first" -> index = 0;
                case "last" -> index = frames.size()-1;
                case "key" -> {
                    while (index < frames.size()-1 && frames.get(++index).action() == Action.MINE) {}
                }
                case "jump" -> {
                    int position;
                    try { position = args.length == 3 ? Integer.parseInt(args[2]) : 0; }
                    catch (NumberFormatException ex) { position = 0; }
                    if (position < 1 || position > frames.size()) {
                        p.sendMessage("用 /sax replay jump <序号>，范围 1–" + frames.size() + "。");
                        return;
                    }
                    index = position-1;
                }
                default -> throw new IllegalArgumentException(action);
            }
            playing = false;
            describe(p);
            if (action.equals("detail")) controls(p);
        }

        private String caption() {
            Frame f = frames.get(index);
            return (index+1) + "/" + frames.size() + " · " + CLOCK.format(Instant.ofEpochMilli(f.time()))
                    + " · " + f.action().label + " " + f.x() + " " + f.y() + " " + f.z();
        }

        void describe(Player p) {
            Frame f = frames.get(index);
            p.sendMessage(text(caption(), GOLD).append(text("  " + f.note(), GRAY)));
            var eye = f.eye();
            if (eye != null) p.sendMessage(String.format(Locale.ROOT,"眼位 %.2f %.2f %.2f · 水平 %.1f° · 俯仰 %.1f°",
                    eye.x(),eye.y(),eye.z(),eye.yaw(),eye.pitch()));
        }

        private void schedule() {
            if (!playing) return;
            long millis = frames.get(index+1).time()-frames.get(index).time();
            nextAt = System.nanoTime() + Math.clamp(millis,400,2000)*1_000_000L;
        }

        void tick(Player p) {
            if (playing && System.nanoTime() >= nextAt) {
                index++;
                touched = System.nanoTime();
                playing = index < frames.size()-1;
                schedule();
            }
            p.sendActionBar(text((playing ? "播放 " : "暂停 ") + caption(), playing ? AQUA : GOLD));
            draw(p);
        }

        // 固定斜俯视。每四 tick 最多 24 个历史点和当前动作，不加载目标所在的区块。
        private void draw(Player player) {
            Frame focus = frames.get(index);
            var eye = player.getEyeLocation();
            var anchor = eye.toVector().add(eye.getDirection().multiply(3.4));
            double yaw = Math.toRadians(eye.getYaw());
            double sin = Math.sin(yaw), cos = Math.cos(yaw);
            for (int i = Math.max(0,index-23); i <= index; i++) {
                Frame f = frames.get(i);
                if (!f.projection() && i != index && f.x()==focus.x() && f.y()==focus.y() && f.z()==focus.z()) continue;
                if (f.projection() && superseded(i)) continue;
                dot(player,anchor,sin,cos,f.x()-focus.x(),f.y()-focus.y(),f.z()-focus.z(),
                        i == index ? BRIGHT[f.action().ordinal()] : TRAIL[f.action().ordinal()]);
            }
            var pose = focus.eye();
            if (pose == null) return;
            double x=pose.x()-focus.x()-.5, y=pose.y()-focus.y()-.5, z=pose.z()-focus.z()-.5;
            double a=Math.toRadians(pose.yaw()), b=Math.toRadians(pose.pitch());
            for (int i=0;i<=3;i++) {
                double d=i*.55;
                dot(player,anchor,sin,cos,x-d*Math.sin(a)*Math.cos(b),y-d*Math.sin(b),
                        z+d*Math.cos(a)*Math.cos(b),i==0 ? EYE : LOOK);
            }
        }

        private boolean superseded(int i) {
            Frame f = frames.get(i);
            for (int j=i+1; j<=index; j++) {
                Frame g = frames.get(j);
                if (g.x()==f.x() && g.y()==f.y() && g.z()==f.z()) return true;
            }
            return false;
        }

        private void dot(Player p, org.bukkit.util.Vector a, double sin, double cos,
                         double x, double y, double z, Particle.DustOptions dust) {
            if (x*x + y*y + z*z > 225) return;
            double right = switch(rotation) { case 0 -> x; case 1 -> z; case 2 -> -x; default -> -z; };
            double depth = switch(rotation) { case 0 -> z; case 1 -> -x; case 2 -> -z; default -> x; };
            double u = right*.115, v = y*.092 - depth*.069, w = y*.069 + depth*.092;
            p.spawnParticle(Particle.DUST,a.getX()-u*cos-w*sin,a.getY()+v,a.getZ()-u*sin+w*cos,
                    1,0,0,0,0,dust);
        }

        private static final Particle.DustOptions EYE = dust(0x359aff,.69f), LOOK = dust(0x61c7ff,.36f);
        private static final Particle.DustOptions[] TRAIL = colors(.46f), BRIGHT = colors(.95f);
        private static Particle.DustOptions[] colors(float size) {
            return new Particle.DustOptions[]{dust(0xffffff,size),dust(0xffb339,size),dust(0x3aff86,size),
                    dust(0x24edff,size),dust(0xe575ff,size)};
        }
        private static Particle.DustOptions dust(int rgb, float size) {
            return new Particle.DustOptions(Color.fromRGB(rgb),size);
        }
    }
}
