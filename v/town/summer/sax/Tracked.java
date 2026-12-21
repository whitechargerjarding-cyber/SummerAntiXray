package town.summer.sax;

import static town.summer.sax.SummerAntiXray.*;

import it.unimi.dsi.fastutil.ints.*;

import java.util.Arrays;

/** One connection's immutable column reference and sparse copy-on-write overlays. */
final class Tracked {
    final Key worldKey;
    final Shared shared;
    // Mutations are confined to this connection's event loop.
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

    // The entity scheduler is the sole writer of this derived candidate list.
    Int2IntOpenHashMap indexed;
    int[] surface;
    volatile long border;
    long validated = -1;
    int[] exposed = Column.EMPTY;
    // One byte per exposed ore, six possible faces. Only the entity thread owns this cache.
    byte[] faces;

    private boolean borrowed;

    // Filter cross-column neighbors once per local revision. Build only on the entity thread.
    int refreshExposure(SummerAntiXray plugin, Sight sight) {
        long epoch = border;
        if (validated == epoch) return 0;
        sight.cached = null;
        // Border validation outlives the grant. Never use a neighbor retained
        // across an arrival or forget to produce that persistent result.
        Arrays.fill(sight.recent, null);
        int[] rough = candidates(plugin);
        Column base = shared.column;
        // Share the six in-column answers. Only the one or two faces that
        // actually cross a seam depend on this connection's neighbour.
        byte[] local =
                edits == null && base.exposed(plugin.shapes) == rough
                        ? base.faces(plugin.shapes)
                        : null;
        IntArrayList kept = null;
        for (int n = 0; n < rough.length; n++) {
            int i = rough[n];
            int edge =
                    ((i & 15) == 0 ? 1 : (i & 15) == 15 ? 2 : 0)
                            | ((i & 240) == 0 ? 16 : (i & 240) == 240 ? 32 : 0);
            boolean capped = i < 256 || i >= (base.slices.length << 12) - 256;
            boolean sealed = false;
            if (edge != 0 || capped) {
                int x = (worldKey.x() << 4) + (i & 15);
                int z = (worldKey.z() << 4) + ((i >> 4) & 15);
                int y = base.minimum + (i >> 8);
                if (local == null || capped) {
                    sealed = sight.sealed(x, y, z);
                } else {
                    long bit = 1L << (i >>> 12);
                    if ((traversed & bit) == 0) traversed |= bit;
                    sealed =
                            (local[n] & ~edge) == 0
                                    && ((edge & 1) == 0 || sight.opaque(x - 1, y, z))
                                    && ((edge & 2) == 0 || sight.opaque(x + 1, y, z))
                                    && ((edge & 16) == 0 || sight.opaque(x, y, z - 1))
                                    && ((edge & 32) == 0 || sight.opaque(x, y, z + 1));
                }
            }
            if (sealed) {
                if (kept == null) {
                    kept = new IntArrayList(rough.length);
                    kept.addElements(0, rough, 0, n);
                }
            } else if (kept != null) kept.add(i);
        }
        exposed = kept == null ? rough : kept.isEmpty() ? Column.EMPTY : kept.toIntArray();
        indexFaces(plugin);
        validated = epoch;
        return rough.length - exposed.length;
    }

    private void indexFaces(SummerAntiXray plugin) {
        int n = exposed.length;
        if (n == 0) {
            faces = null;
            return;
        }
        Column base = shared.column;
        if (edits == null) {
            int[] all = base.exposed(plugin.shapes);
            byte[] src = base.faces(plugin.shapes);
            if (exposed == all) {
                faces = src;
                borrowed = true;
                return;
            }
            if (borrowed || faces == null || faces.length != n) faces = new byte[n];
            borrowed = false;
            int j = 0;
            for (int i = 0; i < all.length && j < n; i++)
                if (all[i] == exposed[j]) faces[j++] = src[i];
            if (j == n) return;
        }
        if (borrowed) faces = null;
        borrowed = false;
        if (faces == null || faces.length < n || faces.length > n * 2) faces = new byte[n];
        int last = (shared.column.slices.length << 12) - 256;
        var shapes = plugin.shapes;
        for (int j = 0; j < n; j++) {
            int i = exposed[j];
            // A face on a column boundary remains possible, even without its neighbour.
            int open = 0;
            if ((i & 15) == 0 || shapes[get(i - 1)] != null) open |= 1;
            if ((i & 15) == 15 || shapes[get(i + 1)] != null) open |= 2;
            if (i < 256 || shapes[get(i - 256)] != null) open |= 4;
            if (i >= last || shapes[get(i + 256)] != null) open |= 8;
            if ((i & 240) == 0 || shapes[get(i - 16)] != null) open |= 16;
            if ((i & 240) == 240 || shapes[get(i + 16)] != null) open |= 32;
            faces[j] = (byte) open;
        }
    }

    long localPass = -1;
    // A completed negative pass is reusable across arrivals only if every
    // column it looked up existed. Never cache a permission to disclose.
    long negativeEye = -1, negativeBorder;
    int localPrefix;
    // Monotone per load, only the scheduler sets bits. Includes full
    // blockers used as shadow proofs and checks of individual faces.
    volatile long traversed;

    boolean nextToOre(int i, int[] mask) {
        // x/z border cells take the conservative path before this call.
        if (i < 256 || i >= shared.column.slices.length * 4096 - 256) return true;
        return mask[get(i - 1)] != 0
                || mask[get(i + 1)] != 0
                || mask[get(i - 16)] != 0
                || mask[get(i + 16)] != 0
                || mask[get(i - 256)] != 0
                || mask[get(i + 256)] != 0;
    }

    int[] candidates(SummerAntiXray plugin) {
        var base = shared.column;
        var patch = edits;
        if (patch == null) {
            indexed = null;
            surface = null;
            return base.exposed(plugin.shapes);
        }
        if (indexed == patch) return surface;
        prepares.increment();
        IntArrayList list = new IntArrayList();
        for (int i : base.ores) consider(i, patch, plugin, list);
        int before = list.size();
        for (int i : additions) consider(i, patch, plugin, list);
        // Keep the height ordering required by the local and opening searches.
        surface = list.toIntArray();
        if (before != surface.length) Arrays.sort(surface);
        indexed = patch;
        return surface;
    }

    int read(int i, Int2IntOpenHashMap m) {
        int id = m.getOrDefault(i, -1);
        return id >= 0 ? id : shared.column.state(i);
    }

    void consider(int i, Int2IntOpenHashMap m, SummerAntiXray p, IntArrayList out) {
        int id = read(i, m);
        if (p.mask[id] == 0) return;
        int x = i & 15, z = (i >>> 4) & 15, y = i >>> 8;
        if (x == 0
                || x == 15
                || z == 0
                || z == 15
                || y == 0
                || y == shared.column.slices.length * 16 - 1
                || p.shapes[read(i - 1, m)] != null
                || p.shapes[read(i + 1, m)] != null
                || p.shapes[read(i - 16, m)] != null
                || p.shapes[read(i + 16, m)] != null
                || p.shapes[read(i - 256, m)] != null
                || p.shapes[read(i + 256, m)] != null) out.add(i);
    }

    // Only ore added outside the immutable base index. Sorted by height, like base.ores.
    volatile int[] additions = Column.EMPTY;
    volatile Int2IntOpenHashMap edits;
    volatile int[] records;

    Tracked(Key k, Shared ref) {
        worldKey = k;
        shared = ref;
        records = ref.column.hosts;
    }

    int index(int x, int y, int z) {
        return ((y - shared.column.minimum) << 8) | ((z & 15) << 4) | (x & 15);
    }

    int get(int i) {
        var m = edits;
        if (m != null) {
            int v = m.getOrDefault(i, -1);
            if (v >= 0) return v;
        }
        return shared.column.state(i);
    }
}
