package town.summer.sax;

/**
 * 每段只包住本次露出的矿物。视线在同一比例处的截面若整个落在实心方块内，
 * 就可以跳过这段。没有证明遮挡时，仍由逐矿射线决定是否公开。
 */
final class SectionOcclusion {
    private SectionOcclusion() {}

    // 两个段内坐标，各 12 位，沿用矿位索引的 YZX 顺序。上端包含整格。
    static int[] bounds(int[] positions) {
        if (positions.length < 3) return Column.EMPTY;
        int[] bounds = new int[(positions[positions.length - 1] >>> 12) + 1];
        for (int first = 0; first < positions.length; ) {
            int section = positions[first] >>> 12;
            int end = first + 1;
            while (end < positions.length && positions[end] >>> 12 == section) end++;
            if (end - first >= 3) {
                int x0 = 15, x1 = 0, z0 = 15, z1 = 0;
                for (int k = first; k < end; k++) {
                    int x = positions[k] & 15, z = positions[k] >> 4 & 15;
                    x0 = Math.min(x0, x);
                    x1 = Math.max(x1, x);
                    z0 = Math.min(z0, z);
                    z1 = Math.max(z1, z);
                }
                int low = (positions[first] & 0xf00) | z0 << 4 | x0;
                int high = (positions[end - 1] & 0xf00) | z1 << 4 | x1;
                bounds[section] = low | high << 12;
            }
            first = end;
        }
        return bounds;
    }

    private static final double EPS = 1e-7;

    // 只缓存上次证实为实心的体积。三轴各占 16 位有符号相对坐标、2 位跨度，
    // 最后 3 位记录投影比例的指数。最长投影 16/8 格，含两端最多触及 4 格。
    private static long volume(int x, int y, int z, int dx, int dy, int dz, int shift) {
        return (x & 0xffffL) | (y & 0xffffL) << 16 | (z & 0xffffL) << 32
                | (long) dx << 48 | (long) dy << 50 | (long) dz << 52 | (long) shift << 54;
    }

    private static boolean contains(long box, int axis, double eye, double t, int lo, int hi) {
        int start = (short) (box >>> (16 * axis));
        int last = start + ((int) (box >>> (48 + 2 * axis)) & 3);
        return eye + (lo - eye) * t >= start + EPS
                && eye + (hi - eye) * t <= last + 1 - EPS;
    }

    static boolean covers(long box, double x, double y, double z, int bounds) {
        double t = 1.0 / (1 << (box >>> 54));
        int high = bounds >>> 12;
        return contains(box, 0, x, t, bounds & 15, (high & 15) + 1)
                && contains(box, 1, y, t, bounds >> 8 & 15, (high >> 8) + 1)
                && contains(box, 2, z, t, bounds >> 4 & 15, (high >> 4 & 15) + 1);
    }

    static long prove(Sight sight, int x, int y, int z, int bounds) {
        double a = sight.ox - x, b = sight.oy - y, c = sight.oz - z;
        int high = bounds >>> 12;
        for (int shift = 5; shift >= 3; shift--) {
            double t = 1.0 / (1 << shift);
            int x0 = (int) Math.floor(a + ((bounds & 15) - a) * t - EPS);
            int y0 = (int) Math.floor(b + ((bounds >> 8 & 15) - b) * t - EPS);
            int z0 = (int) Math.floor(c + ((bounds >> 4 & 15) - c) * t - EPS);
            int x1 = (int) Math.floor(a + ((high & 15) + 1 - a) * t + EPS);
            int y1 = (int) Math.floor(b + ((high >> 8) + 1 - b) * t + EPS);
            int z1 = (int) Math.floor(c + ((high >> 4 & 15) + 1 - c) * t + EPS);
            if (sight.solidBox(x + x0, y + y0, z + z0, x + x1, y + y1, z + z1))
                return volume(x0, y0, z0, x1 - x0, y1 - y0, z1 - z0, shift);
        }
        return 0;
    }
}
