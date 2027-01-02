package town.summer.sax;

import static town.summer.sax.ProjectionStats.prepares;

import town.summer.sax.SummerAntiXray.Key;
import town.summer.sax.SummerAntiXray.Shared;

import it.unimi.dsi.fastutil.ints.*;

import java.util.Arrays;

/** 单连接持有共享列，再叠加本次加载期间的稀疏编辑和公开状态。 */
final class Tracked {
    final Key worldKey;
    final Shared shared;
    // 只有本连接的 Netty 线程能替换这个集合，调度器可以继续读取旧快照。
    volatile IntSet disclosed = IntSets.EMPTY_SET;

    void revoke(int i) {
        if (!disclosed.contains(i)) return;
        if (disclosed.size() == 1) {
            disclosed = IntSets.EMPTY_SET;
            return;
        }
        var copy = new IntOpenHashSet(disclosed);
        copy.remove(i);
        disclosed = copy;
    }

    // Netty 是唯一写入者。相邻列失效也会推进 border，使旧提示自动过期。
    private record Edit(long revision, int index) {}

    private volatile Edit lastEdit;
    volatile long border;

    void changed(int index) {
        lastEdit = new Edit(border + 1, index);
        border++;
    }

    // 以下候选和游标归玩家调度器所有，Netty 不会修改已发布的数组。
    long validated = -1;
    private OreSurface local = OreSurface.EMPTY;
    private OreSurface surface = OreSurface.EMPTY;
    int[] exposed = Column.EMPTY;
    byte[] faces = surface.faces;

    // 邻列变化不影响本列内完全封闭的判定。尚未复核边缘时，保留这些边缘候选。
    int[] openingCandidates() {
        if (validated == border) return exposed;
        Edit edit = lastEdit;
        if (validated < 0 || (edit != null && edit.revision > validated)) return null;
        return local.positions;
    }

    void refreshExposure(SummerAntiXray plugin, Sight sight) {
        long revision = border;
        if (validated == revision) return;
        sight.cached = null;
        Arrays.fill(sight.recent, null);
        var edit = lastEdit;
        int changed = validated >= 0 && validated + 1 == revision
                && edit != null && edit.revision == revision ? edit.index : -1;
        if (validated < 0 || (edit != null && edit.revision > validated)) {
            if (edits != null) prepares.increment();
            local = local.refresh(this, plugin, changed);
        }
        surface = local.filterBorders(this, sight, surface, changed);
        exposed = surface.positions;
        faces = surface.faces;
        validated = revision;
    }

    // 遮挡体只用于否决。跨列的墙体也可能改变，必须核对整个视图的地形修订。
    private long[] shadows;
    private long shadowRevision, shadowGeometry;

    boolean buried(Sight sight, int section, int x, int y, int z, long revision, long geometry) {
        double dx = sight.ox - x, dy = sight.oy - y, dz = sight.oz - z;
        double distance = Math.max(Math.abs(dx - 8), Math.max(Math.abs(dy - 8), Math.abs(dz - 8)));
        if (distance < 20 || distance > 16384) return false;

        int bounds = surface.bounds(section);
        if (shadows != null) {
            if (shadowRevision != revision || shadowGeometry != geometry) {
                Arrays.fill(shadows, 0);
                shadowRevision = revision;
                shadowGeometry = geometry;
            }
            long box = shadows[section];
            if (box != 0 && SectionOcclusion.covers(box, dx, dy, dz, bounds)) {
                sight.reusedBoxes++;
                return true;
            }
        }

        long box = SectionOcclusion.prove(sight, x, y, z, bounds);
        if (box == 0) return false;
        if (shadows == null) {
            shadows = new long[shared.column.slices.length];
            shadowRevision = revision;
            shadowGeometry = geometry;
        }
        shadows[section] = box;
        return true;
    }

    long localPass = -1;
    // 完整遍历只缓存“没有可公开矿物”。路径缺列时，补齐后必须重新判断。
    long negativeEye = -1, negativeBorder;
    int localPrefix;
    // 本次加载期间经过的高度段。由调度器置位，包含整段遮挡和单面检查。
    volatile long traversed;

    boolean nextToOre(int i, int[] mask) {
        // 调用方已经单独处理水平边界，下面的 ±1、±16 不会绕到另一行。
        if (i < 256 || i >= shared.column.slices.length * 4096 - 256) return true;
        return mask[get(i - 1)] != 0
                || mask[get(i + 1)] != 0
                || mask[get(i - 16)] != 0
                || mask[get(i + 16)] != 0
                || mask[get(i - 256)] != 0
                || mask[get(i + 256)] != 0;
    }

    // 只记录共享索引中没有的新增矿位，和共享索引一样按高度排列。
    volatile int[] additions = Column.EMPTY;
    // 单块和段更新都只写一个高度段。未编辑的段保留原切片，射线可直接读调色板。
    volatile Int2IntOpenHashMap[] edits;
    volatile int[] records;
    CaveView.Layer[] caves;
    short[][] caveWalls;
    java.util.BitSet lamps;

    Tracked(Key k, Shared ref) {
        worldKey = k;
        shared = ref;
        records = ref.column.hosts;
    }

    // 列内索引从世界最低层起算，低 8 位依次存 z、x。它可以跨越多个区块段。
    int index(int x, int y, int z) {
        return ((y - shared.column.minimum) << 8) | ((z & 15) << 4) | (x & 15);
    }

    int blockX(int index) {
        return (worldKey.x() << 4) + (index & 15);
    }

    int blockY(int index) {
        return shared.column.minimum + (index >> 8);
    }

    int blockZ(int index) {
        return (worldKey.z() << 4) + ((index >> 4) & 15);
    }

    int get(int i) {
        return shared.column.state(i, edits);
    }
}
