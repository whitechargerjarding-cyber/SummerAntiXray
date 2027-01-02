package town.summer.sax;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;

/** A short sequence of successful mining events, never a claim about the client's camera. */
final class MiningWatch implements Listener {
    private final SummerAntiXray plugin;
    private final BitSet oreStates = Ores.miningStates();
    private final Map<UUID, Trail> miners = new ConcurrentHashMap<>();
    private record Recent(String name, OreHistory history, Trail trail, OreHistory.Snapshot snapshot) {
        ReplayClip clip(UUID id) { return trail == null ? null : trail.clip(id,name,snapshot); }
    }
    private final Map<UUID, Recent> recent = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, Recent> e) { return size() > 64; }
    };

    synchronized OreHistory attach(UUID id) {
        Recent old = recent.get(id);
        if (old == null) return new OreHistory();
        old.history.reconnect();
        return old.history;
    }

    synchronized void detach(UUID id, String name, OreHistory history) {
        Trail trail = miners.remove(id);
        if (history == null) return;
        // 重登后没有新挖掘时保留上一段。冻结投影列表，避免之后的连接补写旧片段。
        Recent old = recent.remove(id);
        if (trail == null && old != null && old.history == history) recent.put(id, old);
        else recent.put(id, new Recent(name, history, trail, trail == null ? null : history.snapshot()));
    }

    ReplayClip latest(UUID id, String name) {
        Trail trail = miners.get(id);
        View view = plugin.sessions.get(id);
        return trail == null || view == null || view.history == null ? null : trail.clip(id,name,view.history.snapshot());
    }

    ReplayClip previous(UUID id) {
        Recent saved;
        synchronized (this) { saved = recent.get(id); }
        return saved == null ? null : saved.clip(id);
    }

    ReplayClip offline(String name) {
        UUID owner = null;
        Recent saved = null;
        synchronized (this) {
            for (var e : recent.entrySet()) {
                if (!e.getValue().name.equalsIgnoreCase(name)) continue;
                if (saved != null) return null;
                owner = e.getKey();
                saved = e.getValue();
            }
        }
        return saved == null ? null : saved.clip(owner);
    }
    private final Map<UUID, String> flagged = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, String> e) { return size() > 64; }
    });
    private final Map<Point, Integer> reference = new HashMap<>();
    private final Map<Point, String> exposure = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Point, String> e) { return size() > 8192; }
    });

    MiningWatch(SummerAntiXray plugin, boolean joint) {
        this.plugin = plugin;
        Path file = plugin.owner.getDataFolder().toPath().resolve("reference.tsv");
        if (joint && Files.exists(file)) {
            try (var lines = Files.newBufferedReader(file)) {
                UUID world = UUID.fromString(lines.readLine());
                String row;
                while ((row = lines.readLine()) != null) {
                    String[] c = row.split("\t");
                    if (c.length != 4) throw new IOException("参考列数不正确");
                    Point p = new Point(world, Integer.parseInt(c[0]), Integer.parseInt(c[1]), Integer.parseInt(c[2]));
                    if (reference.size() >= 100000 || reference.put(p, Integer.parseInt(c[3])) != null)
                        throw new IOException("参考窗口重复或过大");
                }
            } catch (IOException | RuntimeException invalid) {
                reference.clear();
                plugin.owner.getLogger().warning("reference.tsv 无效，跳过参考窗口观察，案件管理不受影响。");
            }
        }
    }

    record Point(UUID world, int x, int y, int z) {
        static Point of(Block b) { return new Point(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ()); }
        boolean adjacent(Point other) {
            return other != null && world.equals(other.world) && Math.abs(x-other.x) <= 1
                    && Math.abs(y-other.y) <= 1 && Math.abs(z-other.z) <= 1;
        }
    }

    static final class Trail {
        private record Step(long time, long order, ReplayClip.Eye eye, Point at, String detail, boolean turn, boolean ore, Integer group,
                            boolean directed, Point opening, MiningRoute branch) {}
        private final ArrayDeque<Step> events = new ArrayDeque<>(128);
        private final Set<Integer> seen = new HashSet<>();
        private final List<Point> openings = new ArrayList<>();
        private Point last;
        private int dx, dz, run, ores, changes, directed, cadence;
        private long time, interval;
        private boolean turned, pending;
        private MiningRoute branch;
        private String dimension;
        private boolean rolled;

        boolean dig(Point p, long now, Integer group, boolean ore, Point discovery, String detail) {
            return dig(p, now, System.nanoTime(), group, ore, discovery, detail, null, false, true, null);
        }

        synchronized boolean dig(Point p, long now, long order, Integer group, boolean ore, Point discovery, String detail,
                                 View view, boolean rare, boolean complete, ReplayClip.Eye eye) {
            long elapsed = now - time;
            if (last != null && (!p.world.equals(last.world) || elapsed >= 60000 || elapsed < 0)) {
                events.clear();
                rolled = false;
                seen.clear();
                openings.clear();
                last = null;
                ores = changes = directed = 0;
            }
            if (events.size() == 128) {
                rolled = true;
                Step old = events.removeFirst();
                if (old.ore) ores--;
                if (old.turn) changes--;
                if (old.directed) directed--;
                if (old.group != null) seen.remove(old.group);
                if (old.opening != null) openings.remove(old.opening);
            }
            boolean linked = p.adjacent(last) && elapsed < 10000;
            int x = linked ? p.x-last.x : 0, z = linked ? p.z-last.z : 0;
            boolean horizontal = x != 0 || z != 0;
            boolean turn = horizontal && run > 0 && (x != dx || z != dz);
            boolean toward = turn && pending;
            if (!linked || turn || ore || p.y != last.y) finish();
            if (!linked) {
                pending = turned = false;
                run = 0;
            } else if (horizontal) {
                if (turn) {
                    changes++;
                    if (toward) directed++;
                    turned = run >= 3 && Math.abs(x)+Math.abs(z) == 1 && Math.abs(dx)+Math.abs(dz) == 1
                            && x*dx + z*dz == 0;
                    if (turned && view != null && !ore && last.y == p.y)
                        branch = new MiningRoute(view, last, dx, dz, x, z);
                    run = 0;
                }
                pending = false;
                run++;
                dx = x;
                dz = z;
            }
            MiningRoute started = branch != null && run == 1 && horizontal ? branch : null;
            if (branch != null && horizontal && branch.step(p, rare, complete)) finish();
            cadence = linked && elapsed >= 100 && Math.abs(elapsed - interval) < 8 ? cadence + 1 : 0;
            interval = elapsed;
            time = now;
            last = p;
            if (ore) ores++;
            if (group != null && seen.add(group)) {
                detail += " 原版空位组 " + group;
                if (turned && run >= 3 && run <= 16) pending = true;
            } else group = null;
            Point opening = null;
            if (discovery != null && turned && run >= 3 && run <= 16 && separate(discovery)) {
                openings.add(discovery);
                opening = discovery;
                detail += " 转向接近新位置，历史证据不完整";
            }
            if (view != null) dimension = view.dimension;
            events.addLast(new Step(now,order,eye,p,detail,turn,ore,group,toward,opening,started));
            return toward && directed == 3 || cadence == 80 || opening != null && openings.size() == 4;
        }

        ReplayClip clip(UUID id, String name, OreHistory.Snapshot history) {
            List<ReplayClip.Frame> frames = new ArrayList<>();
            boolean limited;
            String world;
            synchronized (this) {
                if (events.isEmpty() || dimension == null || history == null) return null;
                world = dimension;
                limited = rolled;
                for (Step step : events) {
                    Point p = step.at;
                    ReplayClip.Action type = step.ore ? ReplayClip.Action.ORE
                            : step.turn ? ReplayClip.Action.TURN : ReplayClip.Action.MINE;
                    String note = step.detail;
                    if (step.branch != null) note += " · 事后汇总 " + step.branch;
                    frames.add(new ReplayClip.Frame(step.time,step.order,type,p.x,p.y,p.z,step.eye,note));
                }
            }
            // 只在复核时合并与挖掘位置相邻的投影，避免把整片洞穴的无关矿位带入回放。
            int digs = frames.size();
            long from = frames.getFirst().time() - 60_000, to = frames.getLast().time() + 60_000;
            for (var change : history.changes()) {
                var s = change.site();
                if (!s.dimension().equals(world) || change.time() < from || change.time() > to) continue;
                for (int i=0; i<digs; i++) {
                    if (!frames.get(i).near(s.x(),s.y(),s.z())) continue;
                    var action = change.hide() ? ReplayClip.Action.HIDE : ReplayClip.Action.SHOW;
                    frames.add(new ReplayClip.Frame(change.time(),change.order(),action,s.x(),s.y(),s.z(),null,
                            Ores.nameOf(s.kind()) + (change.order() < history.connectedAt() ? " · 此前连接" : "")
                                    + " · 投影提交，不能证明已注视"));
                    break;
                }
            }
            frames.sort(Comparator.comparingLong(ReplayClip.Frame::order));
            return new ReplayClip(id,name,world,frames,limited || history.rolled());
        }

        private void finish() {
            if (branch != null) branch.end();
            branch = null;
        }

        private boolean separate(Point p) {
            for (Point q : openings) {
                if (Math.abs(p.x-q.x) <= 8 && Math.abs(p.y-q.y) <= 8 && Math.abs(p.z-q.z) <= 8) return false;
            }
            return true;
        }

        synchronized String summary() {
            return "挖掘 " + events.size() + "，矿格 " + ores + "，转向 " + changes + "，参考组 " + seen.size()
                    + "，转向接近后变向 " + directed + "，分散接近稀矿 " + openings.size() + "，连续相近间隔 " + cadence;
        }

        synchronized String report() {
            StringBuilder out = new StringBuilder();
            if (last != null) out.append("世界 ").append(last.world).append('\n');
            out.append(summary());
            for (Step event : events) {
                Point p = event.at;
                out.append('\n').append(event.time).append(' ').append(p.x).append(' ').append(p.y)
                        .append(' ').append(p.z).append(' ').append(event.detail);
                if (event.branch != null) out.append(' ').append(event.branch);
            }
            return out.toString();
        }
    }

    int references() { return reference.size(); }
    String report(UUID id) {
        Trail t = miners.get(id);
        String hint = flagged.get(id);
        String current = t == null ? "暂无本次连接的采矿记录。" : t.report();
        if (hint == null || current.equals(hint)) return current;
        return "上次观察提示（仅供复核）\n" + hint + "\n当前\n" + current;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent e) {
        if (e.getBlock().getType().name().endsWith("_ORE") || e.getBlock().getType() == Material.ANCIENT_DEBRIS)
            exposure.put(Point.of(e.getBlock()), "玩家放置 " + e.getPlayer().getName() + " " + System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blast(EntityExplodeEvent e) { blast(e.blockList()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blast(BlockExplodeEvent e) { blast(e.blockList()); }

    private void blast(List<Block> blocks) {
        String tag = "爆破 " + System.currentTimeMillis();
        for (Block b : blocks) {
            Point p = Point.of(b);
            exposure.put(p, tag);
        }
    }

    static final int[][] FACES = {{1,0,0},{-1,0,0},{0,1,0},{0,-1,0},{0,0,1},{0,0,-1}};

    private String explosion(Point p) {
        for (int[] f : FACES) {
            String cause = exposure.get(new Point(p.world, p.x+f[0], p.y+f[1], p.z+f[2]));
            if (cause != null && cause.startsWith("爆破")) return cause;
        }
        return null;
    }

    private OreHistory.Entry history(View view, Point point, int id, long now) {
        OreHistory records = view.history;
        if (records == null || id < 0) return null;
        return records.previous(view.dimension,point.x,point.y,point.z,plugin.ores.kind[id],now);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dig(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() != GameMode.SURVIVAL) return;
        View v = plugin.sessions.get(player.getUniqueId());
        if (v == null || v.closed || !v.protecting) return;
        int[] mask = v.mask;
        if (mask == null) return;
        Block b = event.getBlock();
        if (!b.getWorld().getKey().toString().equals(v.dimension)) return;
        Material type = b.getType();
        boolean ore = type.name().endsWith("_ORE") || type == Material.ANCIENT_DEBRIS;
        if (!ore && type != Material.STONE && type != Material.DEEPSLATE && type != Material.NETHERRACK
                && type != Material.TUFF && type != Material.GRANITE && type != Material.DIORITE
                && type != Material.ANDESITE) return;
        Point p = Point.of(b);
        long order = System.nanoTime();
        long now = System.currentTimeMillis();
        String detail = type.name();
        boolean nearby = false, rare = false, uncertain = false, complete = true;
        long geometry = v.geometry, epoch = v.worldEpoch;
        Point discovery = null;
        if (ore) {
            detail += " " + exposure.getOrDefault(p, "来源待核");
            String blast = explosion(p);
            if (blast != null) detail += " 邻近" + blast;
            Tracked c = v.columns.get(View.key(p.x >> 4, p.z >> 4));
            if (c != null) {
                int index = c.index(p.x,p.y,p.z);
                detail += c.disclosed.contains(index) ? " 当前公开" : " 当前未标公开";
                OreHistory.Entry known = history(v,p,c.get(index),now);
                if (known != null) detail += " " + known.describe();
            }
        } else for (int[] f : FACES) {
            int x = p.x + f[0], y = p.y + f[1], z = p.z + f[2];
            Tracked c = v.columns.get(View.key(x >> 4,z >> 4));
            if (c == null) { complete = false; continue; }
            int index = c.index(x,y,z);
            int id = c.get(index);
            if (id < 0) { complete = false; continue; }
            if (!oreStates.get(id)) continue;
            nearby = true;
            Point target = new Point(p.world,x,y,z);
            String prior = exposure.putIfAbsent(target, "相邻开口 " + player.getName() + " " + now);
            detail += " 邻矿(" + x + "," + y + "," + z + ")";
            if (prior != null) detail += " " + prior;
            if (!Ores.scarce(id)) continue;
            rare = true;
            OreHistory.Entry known = history(v,target,id,now);
            String blast = explosion(target);
            if (known != null) detail += " " + known.describe();
            else if (v.history == null || v.history.truncated()) {
                uncertain = true;
                detail += " 历史缺失或已截断";
            } else if (v.history.neighbor(v.dimension,x,y,z,plugin.ores.kind[id],now)) {
                uncertain = true;
                detail += " 邻近同种矿曾公开";
            }
            if (blast != null) detail += " 邻近" + blast;
            if (prior != null || known != null || blast != null || mask[id] == 0 || c.disclosed.contains(index)) {
                uncertain = true;
            } else discovery = target;
        }
        if (v.closed || epoch != v.worldEpoch) return;
        complete &= geometry == v.geometry;
        if (!complete) uncertain = true;
        Trail trail = miners.computeIfAbsent(player.getUniqueId(), k -> new Trail());
        Integer group = nearby || ore || uncertain || reference.isEmpty() || exposure.containsKey(p) ? null : reference.get(p);
        var eye = player.getEyeLocation();
        var pose = new ReplayClip.Eye(eye.getX(),eye.getY(),eye.getZ(),eye.getYaw(),eye.getPitch());
        if (trail.dig(p, now, order, group, ore, uncertain ? null : discovery, detail, v, rare, complete, pose)) {
            flagged.put(player.getUniqueId(), trail.report());
            plugin.owner.getLogger().info("挖矿复核提示 " + player.getName() + " " + trail.summary() + "，仅观察，不自动处罚。");
        }
    }
}
