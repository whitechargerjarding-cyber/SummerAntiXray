package town.summer.sax;

/** Pure sampling policy. Does not know about players, world access, or packet publication. */
public final class RayKernel implements Sight.Rule {
    private static boolean shadows(double dx, double dy, double dz, double x, double y, double z) {
        double t =
                Math.abs(dx) >= Math.abs(dy) && Math.abs(dx) >= Math.abs(dz)
                        ? x / dx
                        : Math.abs(dy) >= Math.abs(dz) ? y / dy : z / dz;
        double margin = .5 * (1 - t) - 1e-7;
        return t > 0
                && margin > 0
                && Math.abs(dx * t - x) < margin
                && Math.abs(dy * t - y) < margin
                && Math.abs(dz * t - z) < margin;
    }

    public boolean visible(Sight s, int x, int y, int z) {
        if (s.blocker) {
            double dx = x + .5 - s.ox, dy = y + .5 - s.oy, dz = z + .5 - s.oz;
            if (shadows(dx, dy, dz, s.bx, s.by, s.bz)
                    || (s.previousBlocker && shadows(dx, dy, dz, s.px, s.py, s.pz))) {
                s.rejected++;
                return false;
            }
        }
        s.shadow = false;
        s.centerHit = false;
        if (s.ray(x, y, z, x + .5, y + .5, z + .5, true)) return true;
        if (s.shadow) return false;
        for (int face = 0; face < 3; face++) {
            double a = face == 0 ? s.ox - x : face == 1 ? s.oy - y : s.oz - z;
            if (a >= 0 && a <= 1) continue;
            int side = a < 0 ? -1 : 1;
            if (s.opaque(
                    x + (face == 0 ? side : 0),
                    y + (face == 1 ? side : 0),
                    z + (face == 2 ? side : 0))) continue;
            double f = side < 0 ? .005 : .995;
            for (int k = 0; k < 5; k++) {
                double u = k == 4 ? .5 : (k & 1) == 0 ? .04 : .96,
                        v = k == 4 ? .5 : (k & 2) == 0 ? .04 : .96;
                if (s.ray(
                        x,
                        y,
                        z,
                        x + (face == 0 ? f : u),
                        y + (face == 1 ? f : face == 0 ? u : v),
                        z + (face == 2 ? f : v),
                        false)) return true;
            }
        }
        return false;
    }

    // At each fraction (1/32, 1/16, 1/8) the rays to the entire section fit
    // inside one box. Only a fully opaque box proves occlusion.
    public boolean buried(Sight s, int x, int y, int z) {
        double dx = x + 8 - s.ox, dy = y + 8 - s.oy, dz = z + 8 - s.oz;
        if (Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))) < 20) return false;
        return s.solidBox(s.ox + dx / 32, s.oy + dy / 32, s.oz + dz / 32, .2500001)
                || s.solidBox(s.ox + dx / 16, s.oy + dy / 16, s.oz + dz / 16, .5000001)
                || s.solidBox(s.ox + dx / 8, s.oy + dy / 8, s.oz + dz / 8, 1.0000001);
    }
}
