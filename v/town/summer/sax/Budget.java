package town.summer.sax;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.*;

/**
 * Each region's player callbacks run sequentially during its tick. No world/region references
 * retained.
 */
final class Budget {
    private final java.lang.reflect.Field regionId;
    private final Method current, id, data, tick;
    private final ThreadLocal<Slice> local = new ThreadLocal<>();
    final LongAdder deferred = new LongAdder(), over = new LongAdder();
    final LongAccumulator maxSpent = new LongAccumulator(Long::max, 0);

    Budget() throws Exception {
        java.lang.reflect.Field field = null;
        Method a = null, b = null, c = null, d = null;
        try {
            a =
                    Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler")
                            .getMethod("getCurrentRegion");
            try {
                b = a.getReturnType().getMethod("getId");
            } catch (NoSuchMethodException folia) {
                field = a.getReturnType().getField("id");
                if (field.getType() != long.class
                        || java.lang.reflect.Modifier.isStatic(field.getModifiers())) throw folia;
            }
            c = a.getReturnType().getMethod("getData");
            d =
                    Class.forName("io.papermc.paper.threadedregions.TickRegions$TickRegionData")
                            .getMethod("getCurrentTick");
        } catch (ClassNotFoundException absent) {
            if (a != null) throw absent;
        }
        regionId = field;
        current = a;
        id = b;
        data = c;
        tick = d;
    }

    final class Slice {
        long region, stamp = -1, used;
        int requests, expected = 1, oldest, priority;
        boolean resumed;

        Slice(long key, long t) {
            region = key;
            stamp = t;
        }

        void inherit(Slice prev) {
            // Canvas can move this region to another worker between ticks.
            // Connections carry only the last slice, with no world or previous-slice link.
            if (resumed || prev == null || prev.region != region || prev.stamp + 1 != stamp) return;
            expected = Math.max(1, prev.requests);
            priority = prev.oldest;
            resumed = true;
        }

        long allowance(int waited, boolean local) {
            long left = 2_000_000 - used;
            int remaining = Math.max(1, expected - requests++);
            if (priority > waited) {
                // Reserve part of the same pot for the oldest skipped callback.
                // If even the reserve overran repeatedly, yield one turn unconditionally.
                if (priority >= 5) left = 0;
                else left -= local ? 240_000 : 420_000;
            }
            if (left <= 0) {
                oldest = Math.max(oldest, waited + 1);
                deferred.increment();
                return 0;
            }
            if (waited >= priority) priority = 0;
            return Math.min(420_000, Math.max(1, left / remaining));
        }

        void charge(long ns) {
            if (used <= 2_000_000 && used + ns > 2_000_000) over.increment();
            used += ns;
            maxSpent.accumulate(used);
        }
    }

    Slice now(Slice previous) {
        Slice s = local.get();
        long key = 0, t;
        try {
            if (current == null) t = org.bukkit.Bukkit.getCurrentTick();
            else {
                Object r = current.invoke(null);
                key = regionId == null ? ((Number) id.invoke(r)).longValue() : regionId.getLong(r);
                t = ((Number) tick.invoke(data.invoke(r))).longValue();
            }
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
        if (s == null || s.stamp != t || s.region != key) local.set(s = new Slice(key, t));
        s.inherit(previous);
        return s;
    }
}
