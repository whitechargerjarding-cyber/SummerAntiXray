package town.summer.sax;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.List;

/** 只记录本插件已提交的公开和重藏。缺记录、重发和断线都不能证明玩家不知情。 */
final class OreHistory {
    private static final int CAPACITY = 1024;
    private static final long DAY = 86_400_000L;
    private volatile boolean truncated;
    record Site(String dimension, int x, int y, int z, int kind) {}
    record Change(Site site, boolean hide, long time, long order) {}
    private final ArrayDeque<Change> changes = new ArrayDeque<>();
    private boolean rolled;

    record Snapshot(List<Change> changes, boolean rolled, long connectedAt) {}
    private long connectedAt = System.nanoTime();

    synchronized void reconnect() { connectedAt = System.nanoTime(); }
    synchronized Snapshot snapshot() { return new Snapshot(List.copyOf(changes), rolled, connectedAt); }

    record Entry(long first, long last, long hidden) {
        String describe() {
            return "本连接或此前同账号曾公开 " + first + " 最近公开 " + last
                    + (hidden == 0 ? "" : " 最近重藏 " + hidden);
        }
    }

    // 归属一个 UUID，不持有玩家、区块或连接。只锁单次查表，禁止在此调用世界或网络接口。
    private final Map<Site, Entry> records = new LinkedHashMap<>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Site, OreHistory.Entry> e) {
            if (size() <= CAPACITY) return false;
            truncated = true;
            return true;
        }
    };

    synchronized void commit(String dimension, int x, int y, int z, int kind, boolean hide, long now) {
        long order = System.nanoTime();
        Site site = new Site(dimension, x, y, z, kind);
        if (changes.size() == 256) {
            changes.removeFirst();
            rolled = true;
        }
        changes.addLast(new Change(site, hide, now, order));
        Entry old = records.get(site);
        if (hide) {
            if (old != null) records.put(site, new Entry(old.first, old.last, now));
        } else if (old == null || now - old.last > DAY) {
            records.put(site, new Entry(now, now, 0));
        } else {
            records.put(site, new Entry(old.first, now, old.hidden));
        }
    }

    synchronized Entry previous(String dimension, int x, int y, int z, int kind, long now) {
        Entry entry = records.get(new Site(dimension, x, y, z, kind));
        return entry != null && now - entry.last <= DAY ? entry : null;
    }

    boolean truncated() { return truncated; }

    // 同矿脉相邻格只作为减疑依据，不代表目标格本身曾公开。
    synchronized boolean neighbor(String dimension, int x, int y, int z, int kind, long now) {
        if (records.isEmpty()) return false;
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    if (previous(dimension,x+dx,y+dy,z+dz,kind,now) != null) return true;
                }
        return false;
    }
}
