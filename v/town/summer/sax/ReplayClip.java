package town.summer.sax;

import java.util.*;

/** 不保留世界、玩家或可变的支路。案卷只读取冻结时的数据。 */
record ReplayClip(UUID owner, String name, String dimension, List<Frame> frames, boolean limited) {
    private static final int MAX_FRAMES = 128 + 256;
    enum Action {
        MINE("挖掘"), TURN("转向"), ORE("采矿"), SHOW("公开"), HIDE("重藏");

        final String label;
        Action(String label) { this.label = label; }
    }

    record Eye(double x, double y, double z, float yaw, float pitch) {
        Eye {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch))
                throw new IllegalArgumentException("回放眼位无效");
        }
    }

    record Frame(long time, long order, Action action, int x, int y, int z, Eye eye, String note) {
        boolean projection() { return action == Action.SHOW || action == Action.HIDE; }
        boolean near(int a, int b, int c) {
            return Math.abs(x-a) <= 1 && Math.abs(y-b) <= 1 && Math.abs(z-c) <= 1;
        }
    }

    ReplayClip {
        frames = List.copyOf(frames);
        if (frames.isEmpty() || frames.size() > MAX_FRAMES) throw new IllegalArgumentException("回放帧数无效");
    }

    // Properties 已负责转义换行，内部用一个版本头加定长字段，不依赖 Java 对象序列化。
    String encode() {
        StringBuilder out = new StringBuilder("1\t").append(owner).append('\t').append(dimension)
                .append('\t').append(limited ? 1 : 0).append('\t').append(frames.size());
        for (Frame f : frames) {
            out.append('\n').append(f.time).append('\t').append(f.action).append('\t').append(f.x)
                    .append('\t').append(f.y).append('\t').append(f.z).append('\t');
            Eye e = f.eye;
            if (e != null) out.append(e.x).append(',').append(e.y).append(',').append(e.z)
                    .append(',').append(e.yaw).append(',').append(e.pitch);
            out.append('\t').append(f.note.replace('\n',' ').replace('\r',' ').replace('\t',' '));
        }
        return out.toString();
    }

    static ReplayClip decode(UUID owner, String name, String raw) {
        if (raw == null || raw.isEmpty()) return null;
        if (raw.length() > 512_000) throw new IllegalArgumentException("回放过大");
        String[] rows = raw.split("\n", MAX_FRAMES + 2);
        String[] h = rows[0].split("\t", -1);
        if (h.length != 5 || !h[0].equals("1") || !h[1].equals(owner.toString())
                || !h[2].matches("[a-z0-9._-]+:[a-z0-9_./-]+") || !h[3].matches("[01]")
                || Integer.parseInt(h[4]) != rows.length - 1 || rows.length > MAX_FRAMES + 1)
            throw new IllegalArgumentException("回放头无效");
        List<Frame> frames = new ArrayList<>();
        for (int i=1; i<rows.length; i++) {
            String[] p = rows[i].split("\t", -1);
            if (p.length != 7 || p[6].length() > 4096) throw new IllegalArgumentException("回放帧无效");
            Eye eye = null;
            if (!p[5].isEmpty()) {
                String[] e = p[5].split(",", -1);
                if (e.length != 5) throw new IllegalArgumentException("回放眼位缺失");
                eye = new Eye(Double.parseDouble(e[0]), Double.parseDouble(e[1]), Double.parseDouble(e[2]),
                        Float.parseFloat(e[3]), Float.parseFloat(e[4]));
            }
            Frame f = new Frame(Long.parseLong(p[0]), i, Action.valueOf(p[1]), Integer.parseInt(p[2]),
                    Integer.parseInt(p[3]), Integer.parseInt(p[4]), eye, p[6]);
            if (f.projection() != (eye == null)) throw new IllegalArgumentException("回放事件类型不符");
            frames.add(f);
        }
        return new ReplayClip(owner, name, h[2], frames, h[3].equals("1"));
    }
}
