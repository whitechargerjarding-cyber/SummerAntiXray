package town.summer.sax;

import net.minecraft.core.BlockPos;

/** 单次区块段更新的包围盒。仅排除不相交的视线，不决定是否公开。 */
final class EditBounds {
    private double cx, cy, cz;
    private double dx, dy, dz;

    void set(long low, long high, double ox, double oy, double oz) {
        int x = BlockPos.getX(low), y = BlockPos.getY(low), z = BlockPos.getZ(low);
        dx = (BlockPos.getX(high) - x) * .5;
        dy = (BlockPos.getY(high) - y) * .5;
        dz = (BlockPos.getZ(high) - z) * .5;
        cx = x + .5 + dx - ox;
        cy = y + .5 + dy - oy;
        cz = z + .5 + dz - oz;
    }

    // 改动格和目标格各占半格。段中心到任一格中心另有最多 7.5 格偏移。
    boolean block(double x, double y, double z) {
        return intersects(x, y, z, cx, cy, cz, dx + 1.000001, dy + 1.000001, dz + 1.000001);
    }

    boolean section(double x, double y, double z) {
        return intersects(x, y, z, cx, cy, cz, dx + 8.500001, dy + 8.500001, dz + 8.500001);
    }

    boolean column(double x, double z) {
        return intersects(x, 0, z, cx, 0, cz, dx + 8.500001, 0, dz + 8.500001);
    }

    // 眼位为原点。检查线段与包围盒在三条坐标轴及三条叉积轴上的投影。
    static boolean intersects(double x, double y, double z, double hx, double hy, double hz,
            double rx, double ry, double rz) {
        if (hx > Math.max(0, x) + rx || hx < Math.min(0, x) - rx
                || hy > Math.max(0, y) + ry || hy < Math.min(0, y) - ry
                || hz > Math.max(0, z) + rz || hz < Math.min(0, z) - rz) return false;
        return Math.abs(x * hy - y * hx) <= ry * Math.abs(x) + rx * Math.abs(y)
                && Math.abs(x * hz - z * hx) <= rz * Math.abs(x) + rx * Math.abs(z)
                && Math.abs(y * hz - z * hy) <= rz * Math.abs(y) + ry * Math.abs(z);
    }
}
