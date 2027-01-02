"""Independent corner/slot test of the production cave projection math. Run from the source root."""
from pathlib import Path
import subprocess
import tempfile

mask = Path("v/town/summer/sax/CaveMask.java").read_text(encoding="utf-8")
math = mask[mask.index("    private boolean blocked"):mask.index("    private boolean solid")]
bits = mask[mask.index("    private static int group"):mask.index("    static long[] groups")]
rows = mask[mask.index("    private boolean solid"):mask.index("    private short[] rows")]
put = mask[mask.index("    private static void put"):mask.index("    private static short[] rockRows")]
rectangles = """
class WallGrid {
    final short[][] area = new short[64][512];

    short[] rows(int x,int y,int z) {
        if (x < -2 || x > 1 || y < -2 || y > 1 || z < -2 || z > 1) return null;
        return area[(x+2)*16+(y+2)*4+z+2];
    }
""" + rows + put + """
    void run() {
        Random r=new Random(92245);
        boolean[] rock=new boolean[64*64*64];
        java.util.Arrays.fill(rock,true);
        for (short[] grid:area) java.util.Arrays.fill(grid,(short)-1);
        int positive=0;
        for (int t=0;t<100000;t++) {
            int x=r.nextInt(64), y=r.nextInt(64), z=r.nextInt(64);
            boolean value=r.nextInt(16)!=0;
            rock[(x*64+y)*64+z]=value;
            put(rows((x-32)>>4,(y-32)>>4,(z-32)>>4), (y&15)*256+(z&15)*16+(x&15), value);
            int axis=t%3, plane=r.nextInt(64)-32;
            int u=r.nextInt(54)-32,v=r.nextInt(54)-32;
            int lastU=u+r.nextInt(19),lastV=v+r.nextInt(19);
            boolean should=true;
            outer: for (int i=u;i<=lastU;i++) for (int j=v;j<=lastV;j++) {
                int a=32+(axis==0?plane:axis==1?j:i);
                int b=32+(axis==0?i:axis==1?plane:j);
                int c=32+(axis==0?j:axis==1?i:plane);
                if (a>=64 || b>=64 || c>=64 || !rock[(a*64+b)*64+c]) {
                    should=false;
                    break outer;
                }
            }
            if (should) positive++;
            if (solid(axis,plane,u,lastU,v,lastV)!=should) throw new AssertionError("rectangle "+t);
        }
        if (positive==0 || positive==100000) throw new AssertionError("fixture");
        System.out.println("rectangles=100000 solid="+positive+" bad=0");
    }
}
"""
code = """
import java.util.Random;

class CheckCave {
    int x, y, z, a, b, c, size;
    long planes;
    static class Height { int low=-8192, sectionCount=1024; }
    final Height view = new Height();
    int wall, wallAxis;
    boolean hole;
    int hu, hv;
""" + bits + math + """
    // A real sight line crossing a missing block at this plane must never be covered.
    private boolean solid(int axis, int plane, int minU, int maxU, int minV, int maxV) {
        if (axis != wallAxis || wall != plane) return false;
        return !hole || hu < minU || hu > maxU || hv < minV || hv > maxV;
    }

    int run() {
        for (int i=0; i<4096; i++) {
            if (local(group(i),bit(i)) != i) throw new AssertionError("group order");
        }
        Random random = new Random(0x41C0FFEE);
        int cases=0;
        int[] eye=new int[3], target=new int[3];
        double[] ray=new double[3], end=new double[3];
        for (int t=0; t<8192; t++) {
            int k=t%3, dir=(t&1)==0 ? 1 : -1;
            size=(t&2)==0 ? 2 : 4;
            for (int i=0; i<3; i++) {
                eye[i]=random.nextInt(10000)-5000;
                target[i]=eye[i]+random.nextInt(16)-8;
            }
            int gap = random.nextInt(55)+10;
            target[k]=eye[k]+dir*gap-(dir<0 ? size-1 : 0);
            int skip = (1 << random.nextInt(6))-1;
            if (skip>=gap-6) skip=0;
            if (t>=4096) {
                // Only the secondary axis has a complete wall, at a previously skipped offset.
                skip=(t&4)==0 ? 2 : 11;
                gap=20;
                target[k]=eye[k]+dir*gap-(dir<0 ? size-1 : 0);
                target[(k+1)%3]=eye[(k+1)%3]+28;
            }
            wallAxis=k;
            wall=eye[k]+dir*(gap-1-skip);
            x=eye[0];y=eye[1];z=eye[2];
            a=target[0];b=target[1];c=target[2];
            hole=false;
            if (!blocked(a,b,c,size)) throw new AssertionError("solid wall not detected");
            hole=true;
            for (int corners=0; corners<64; corners++) {
                for (int i=0; i<3; i++) {
                    ray[i]=eye[i]+(((corners>>i)&1)==0 ? -4 : 5);
                    end[i]=target[i]+(((corners>>(i+3))&1)==0 ? 0 : size);
                }
                double f=(wall+.5-ray[k])/(end[k]-ray[k]);
                if (!(f>0 && f<1)) throw new AssertionError("invalid fixture");
                int u=(k+1)%3, v=(k+2)%3;
                hu=(int)Math.floor(ray[u]+(end[u]-ray[u])*f);
                hv=(int)Math.floor(ray[v]+(end[v]-ray[v])*f);
                if (blocked(a,b,c,size)) throw new AssertionError("missed slot "+t+"/"+corners);
                cases++;
            }
        }
        view.low=-64;
        view.sectionCount=24;
        wallAxis=1;
        wall=320;
        hole=false;
        for (int height:new int[]{2048,1000000,-2048}) {
            planes=0;
            x=z=0;
            y=height;
            if (blocked(0,-32,0,4) || planes>14) throw new AssertionError("unbounded "+planes);
        }
        return cases;
    }

    public static void main(String[] args) {
        new WallGrid().run();
        System.out.println("groupRoundtrip=4096 solidPlanes=8192 highAltitude=3 cornerSlots="+new CheckCave().run());
    }
}
""" + rectangles
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "CheckCave.java"
    path.write_text(code, encoding="utf-8")
    subprocess.run(["java", "-Xmx96m", "-Dfile.encoding=UTF-8", path], check=True)
