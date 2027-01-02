package town.summer.sax;

import java.util.BitSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import town.summer.sax.MiningWatch.Point;

/** 水平转向时冻结六步支路对照。只读该连接已有的快照，结果供复核，不参与处罚。 */
final class MiningRoute {
    private static final int LENGTH = 6;
    private static final BitSet ROCK = new BitSet();
    static {
        for (var block : new Block[] {Blocks.STONE, Blocks.DEEPSLATE, Blocks.NETHERRACK, Blocks.TUFF,
                Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE}) {
            for (var state : block.getStateDefinition().getPossibleStates()) ROCK.set(Block.getId(state));
        }
    }

    private final int y;
    private final String comparison;
    private int steps;
    private boolean near, incomplete;
    private boolean ended;

    MiningRoute(View view, Point origin, int oldX, int oldZ, int dx, int dz) {
        y = origin.y();
        long revision = view.revision;
        long geometry = view.geometry;
        long epoch = view.worldEpoch;
        int options = 0, hits = 0;
        for (int[] d : MiningWatch.FACES) {
            int x = d[0], z = d[2];
            if (d[1] != 0 || x == dx && z == dz || x == -oldX && z == -oldZ) continue;
            int result = probe(view, origin, x, z);
            if (result < 0) continue;
            options++;
            hits += result;
        }
        comparison = options == 0 || view.revision != revision || geometry != view.geometry
                || epoch != view.worldEpoch || view.closed
                ? "对照不足" : "同高六步快照估计邻稀矿 " + hits + "/" + options;
    }

    private static int probe(View view, Point origin, int dx, int dz) {
        int x = origin.x(), y = origin.y(), z = origin.z();
        int hit = 0;
        Tracked c = null;
        for (int step = 0; step < LENGTH; step++) {
            x += dx;
            z += dz;
            if (c == null || c.worldKey.x() != x >> 4 || c.worldKey.z() != z >> 4)
                c = view.columns.get(View.key(x >> 4, z >> 4));
            if (c == null) return -1;
            int state = c.get(c.index(x, y, z));
            if (state < 0 || !ROCK.get(state)) return -1;
            for (int[] face : MiningWatch.FACES) {
                int a = x + face[0], b = y + face[1], d = z + face[2];
                Tracked column = (a >> 4) == (x >> 4) && (d >> 4) == (z >> 4)
                        ? c : view.columns.get(View.key(a >> 4, d >> 4));
                if (column == null) return -1;
                int id = column.get(column.index(a, b, d));
                if (id < 0) return -1;
                if (Ores.scarce(id)) hit = 1;
            }
        }
        return hit;
    }

    boolean step(Point p, boolean rare, boolean complete) {
        if (p.y() != y) return true;
        incomplete |= !complete;
        near |= rare;
        return ++steps == LENGTH;
    }

    void end() { ended = true; }

    @Override public String toString() {
        String result;
        if (incomplete) result = "样本不足";
        else if (steps == LENGTH) result = near ? "邻稀矿" : "未邻稀矿";
        else result = ended ? "中断" : "进行中";
        return "支路 " + steps + "/" + LENGTH + " " + result + "，" + comparison;
    }
}
