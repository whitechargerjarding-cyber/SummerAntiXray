package town.summer.sax;

import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/** 本次插件加载期间所有连接的累计值。Netty 和区域线程只更新计数，命令读取时才拼文本。 */
final class ProjectionStats {
    private ProjectionStats() {}

    // 整列共享、编码和原包替换。
    static final LongAdder concurrentBuilds = new LongAdder();
    static final LongAdder builds = new LongAdder();
    static final LongAdder hits = new LongAdder();
    static final LongAdder skipped = new LongAdder();
    static final LongAdder scanned = new LongAdder();
    static final LongAdder projected = new LongAdder();
    static final LongAdder retained = new LongAdder();
    static final LongAdder slow = new LongAdder();
    static final LongAdder compareNs = new LongAdder();
    static final LongAdder encodeNs = new LongAdder();
    static final LongAdder decodeNs = new LongAdder();
    static final LongAccumulator peakDecode = new LongAccumulator(Long::max, 0);

    // 候选筛选与通视复核。每次预算结束时合并高频计数。
    static final LongAdder prepares = new LongAdder();
    static final LongAdder reusedColumns = new LongAdder();
    static final LongAdder visits = new LongAdder();
    static final LongAdder blocked = new LongAdder();
    static final LongAdder boxHits = new LongAdder();
    static final LongAdder slabs = new LongAdder();
    static final LongAdder faceSkips = new LongAdder();
    static final LongAdder columnSkips = new LongAdder();
    static final LongAdder coneSkips = new LongAdder();
    static final LongAdder shadowSkips = new LongAdder();
    static final LongAdder stateReads = new LongAdder();
    static final LongAdder rays = new LongAdder();
    static final LongAdder reviews = new LongAdder();
    static final LongAdder openingChecks = new LongAdder();
    static final LongAdder openingHits = new LongAdder();
    static final LongAdder traceNs = new LongAdder();
    static final LongAccumulator maxWait = new LongAccumulator(Long::max, 0);

    // 一个发布批次可以包含多种更新，恢复和重藏按矿位计数。
    static final LongAdder changes = new LongAdder();
    static final LongAdder same = new LongAdder();
    static final LongAdder effects = new LongAdder();
    static final LongAdder writes = new LongAdder();
    static final LongAdder updates = new LongAdder();
    static final LongAdder restored = new LongAdder();
    static final LongAdder rehides = new LongAdder();
    static final LongAdder stale = new LongAdder();
    static final LongAdder errors = new LongAdder();
    static final LongAdder queueNs = new LongAdder();
    static final LongAccumulator maxQueue = new LongAccumulator(Long::max, 0);

    // 现有采样工具读取这一行。保留字段名、单位和顺序。
    static String summary(SummerAntiXray plugin) {
        var budget = plugin.budget;
        int pending = plugin.sessions.values().stream().mapToInt(view -> view.pending).sum();
        return "SAX_STATS cache=" + plugin.cache.size()
                + " builds=" + builds + " hits=" + hits
                + " skip=" + skipped + " scan=" + scanned + " masks=" + projected
                + " changes=" + changes + " same=" + same
                + " visits=" + visits + " sealed=" + blocked + " reused=" + reusedColumns
                + " reviews=" + reviews + " rehides=" + rehides + " updates=" + updates
                + " groupSkips=" + slabs + " faceSkips=" + faceSkips + " coneSkips=" + coneSkips
                + " reads=" + stateReads + " shadowSkips=" + shadowSkips + " rays=" + rays
                + " restores=" + restored + " stale=" + stale + " errors=" + errors
                + " decodeNs=" + decodeNs + " traceNs=" + traceNs
                + " openingChecks=" + openingChecks + " openingHits=" + openingHits
                + " users=" + plugin.sessions.size()
                + " compareNs=" + compareNs + " encodeNs=" + encodeNs
                + " retained=" + retained + " effects=" + effects
                + " peakDecode=" + peakDecode + " slow=" + slow
                + " writes=" + writes + " queueNs=" + queueNs + " maxQueue=" + maxQueue
                + " over=" + budget.over + " deferred=" + budget.deferred
                + " peakBudget=" + budget.maxSpent + " maxWait=" + maxWait
                + " prepares=" + prepares + " pending=" + pending + " boxHits=" + boxHits
                + " concurrentBuilds=" + concurrentBuilds + " columnSkips=" + columnSkips;
    }
}
