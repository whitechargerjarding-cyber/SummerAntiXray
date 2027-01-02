package town.summer.sax;

import java.util.Arrays;
import java.util.SplittableRandom;

// Stand-ins for a single sampled cross section. No world or server required.
final class Column {
    static final int[] EMPTY = {};
}

final class Sight {
    double ox, oy, oz;
    int accept, calls, baseX, baseY, baseZ;
    int x0, y0, z0, x1, y1, z1;

    boolean solidBox(int x, int y, int z, int xx, int yy, int zz) {
        if (++calls != accept) return false;
        x0 = x - baseX;
        y0 = y - baseY;
        z0 = z - baseZ;
        x1 = xx - baseX + 1;
        y1 = yy - baseY + 1;
        z1 = zz - baseZ + 1;
        return true;
    }
}

final class CheckSections {
    // Check every corner, without decoding the production bounds or cache key.
    private static void verify(Sight s, int[] ores, double x, double y, double z) {
        double t = 1.0 / (64 >> s.accept);
        for (int p : ores) {
            for (int corner = 0; corner < 8; corner++) {
                double ax = x * (1 - t) + ((p & 15) + (corner & 1)) * t;
                double ay = y * (1 - t) + ((p >> 8 & 15) + (corner >> 1 & 1)) * t;
                double az = z * (1 - t) + ((p >> 4 & 15) + (corner >> 2)) * t;
                if (ax < s.x0 || ax > s.x1 || ay < s.y0 || ay > s.y1 || az < s.z0 || az > s.z1)
                    throw new AssertionError("missed corner");
            }
        }
    }

    public static void main(String[] args) {
        var rng = new SplittableRandom(330);
        var sight = new Sight();
        int reused = 0, fallback = 0;
        for (int i = 0; i < 100_000; i++) {
            int section = rng.nextInt(64);
            int[] ores = new int[3 + rng.nextInt(30)];
            for (int n = 0; n < ores.length; n++) ores[n] = (section << 12) + rng.nextInt(4096);
            Arrays.sort(ores);
            int bounds = SectionOcclusion.bounds(ores)[section];
            sight.ox = rng.nextDouble(-512, 512);
            sight.oy = rng.nextDouble(-280, 280);
            sight.oz = rng.nextDouble(-512, 512);
            sight.baseX = 16 * rng.nextInt(-1_800_000, 1_800_000);
            sight.baseY = 16 * (section - 4);
            sight.baseZ = 16 * rng.nextInt(-1_800_000, 1_800_000);
            sight.ox += sight.baseX;
            sight.oy += sight.baseY;
            sight.oz += sight.baseZ;
            sight.calls = 0;
            sight.accept = i % 4;
            long proof = SectionOcclusion.prove(sight, sight.baseX, sight.baseY, sight.baseZ, bounds);
            sight.ox -= sight.baseX;
            sight.oy -= sight.baseY;
            sight.oz -= sight.baseZ;
            if (sight.accept == 0) {
                if (proof != 0) throw new AssertionError("unproven");
                continue;
            }
            if (proof == 0) throw new AssertionError("lost witness");
            verify(sight, ores, sight.ox, sight.oy, sight.oz);
            double step = i % 5 == 0 ? 8 : .18;
            double x = sight.ox + rng.nextDouble(-step, step);
            double y = sight.oy + rng.nextDouble(-step, step);
            double z = sight.oz + rng.nextDouble(-step, step);
            if (SectionOcclusion.covers(proof, x, y, z, bounds)) {
                verify(sight, ores, x, y, z);
                reused++;
            } else fallback++;
        }
        if (reused == 0 || fallback == 0) throw new AssertionError();
        System.out.println("sections=100000 rejected=25000 reused=" + reused + " fallback=" + fallback);
    }
}
