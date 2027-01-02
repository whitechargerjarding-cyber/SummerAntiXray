package town.summer.sax;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

/** 单连接、单坐标，只在 Netty 线程记录本插件的出站选择，不代表客户端确认。 */
final class BlockWatch {
    private final int x, y, z;
    private final long expires = System.nanoTime() + 30_000_000_000L;
    private long changed;
    private int input, output, total, repeats;
    private String source;
    private int previous = -1;
    private long transition;

    BlockWatch(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    boolean matches(int px, int py, int pz) {
        return px == x && py == y && pz == z;
    }

    boolean expired() {
        return System.nanoTime() - expires >= 0;
    }

    void column(SummerAntiXray.Key key, Column column, byte[] payload) {
        if (key.x() != (x >> 4) || key.z() != (z >> 4) || expired()) return;
        int i = ((y - column.minimum) << 8) | ((z & 15) << 4) | (x & 15);
        int id = column.state(i);
        if (id < 0) return;
        try {
            record("整块", id, payload == column.raw ? id : Column.readState(payload, i));
        } catch (RuntimeException e) {
            // 诊断失败不能打断正常发包，也不能继续显示过时的结果。
            record("整块读取失败", id, -1);
        }
    }

    void block(BlockPos pos, int before, int after, String kind) {
        if (matches(pos.getX(), pos.getY(), pos.getZ()) && !expired()) record(kind, before, after);
    }

    void unload(int cx, int cz) {
        if (cx == (x >> 4) && cz == (z >> 4)) {
            total = repeats = 0;
            source = null;
            previous = -1;
        }
    }

    private void record(String kind, int before, int after) {
        repeats = total > 0 && after == output && after >= 0 ? repeats + 1 : 0;
        long now = System.nanoTime();
        if (total > 0 && after != output) {
            previous = output;
            transition = now;
        }
        total++;
        source = kind;
        input = before;
        output = after;
        changed = now;
    }

    String report() {
        if (total == 0) return "。跟踪中，尚未观察到该位置的出站更新。";
        long age = (System.nanoTime() - changed) / 1_000_000L;
        return "。最近一次 " + source + "，" + age + " ms 前，原状态=" + Block.stateById(input)
                + "，Summer 出站=" + (output < 0 ? "未知" : Block.stateById(output))
                + "，共 " + total + " 次，连续同状态 " + repeats + " 次。"
                + (previous < 0 ? "" : "上次切换前=" + Block.stateById(previous)
                        + "，切换距今 " + (System.nanoTime() - transition) / 1_000_000L + " ms。");
    }
}
