"""Validate rejection witnesses against an independent, unshrunk slab oracle."""
from pathlib import Path
import subprocess, tempfile
src=Path('v/town/summer/sax/Sight.java').read_text(encoding='utf8')
impl=src[src.index('    private static boolean crosses'):src.index('    public boolean ray')]
bounds = Path('v/town/summer/sax/EditBounds.java').read_text(encoding='utf8')
volume = bounds[bounds.index('    static boolean intersects('):bounds.rindex('}')]
gate_start = src.index('    private boolean pathBlocked(')
gate = src[gate_start:src.index('\n    }', gate_start) + 6]
kernel = Path('v/town/summer/sax/RayKernel.java').read_text(encoding='utf8')
wall = kernel[kernel.index('    static boolean shadows('):kernel.index('    public boolean visible(')]
code='class Check {\n'+impl+volume+gate+wall+'''
    double ox,oy,oz, minX,minY,minZ,maxX,maxY,maxZ;
    int plane;
    int calls;
    boolean solidBox(double x,double y,double z,double half) {
        if (++calls != plane) return false;
        minX=Math.floor(x-half); maxX=Math.floor(x+half);
        minY=Math.floor(y-half); maxY=Math.floor(y+half);
        minZ=Math.floor(z-half); maxZ=Math.floor(z+half);
        return true;
    }

    void checkPlanes() {
        var r=new java.util.SplittableRandom(336);
        int count=0;
        for (int n=0; n<200_000; n++) {
            int x=r.nextInt(-29999000,29999000), y=r.nextInt(-2048,2048);
            int z=r.nextInt(-29999000,29999000);
            ox=x+r.nextInt(-160,161)+(n%2==0 ? 0 : r.nextDouble());
            oy=y+r.nextInt(-160,161)+(n%3==0 ? .5 : r.nextDouble());
            oz=z+r.nextInt(-160,161)+(n%4==0 ? .99999999 : r.nextDouble());
            double dx=x+.5-ox, dy=y+.5-oy, dz=z+.5-oz;
            boolean near=dx*dx+dy*dy+dz*dz < 144;
            for (plane=1; plane<=2; plane++) {
                calls=0;
                boolean rejected=pathBlocked(x,y,z);
                if (near) {
                    if (rejected || calls!=0) throw new AssertionError("near ore");
                    continue;
                }
                if (!rejected || calls!=plane) throw new AssertionError("missing plane "+plane);
                if (minX<=x && x<=maxX && minY<=y && y<=maxY && minZ<=z && z<=maxZ)
                    throw new AssertionError("ore used as blocker");
                double t=plane==1 ? .5 : .75;
                for (int corner=0; corner<8; corner++) {
                    double a=Math.floor((1-t)*ox + t*(x+(corner&1)));
                    double b=Math.floor((1-t)*oy + t*(y+(corner>>1&1)));
                    double c=Math.floor((1-t)*oz + t*(z+(corner>>2)));
                    if (a<minX || a>maxX || b<minY || b>maxY || c<minZ || c>maxZ)
                        throw new AssertionError("missed corner at "+n+" plane "+plane);
                }
                count++;
            }
        }
        if (count<380_000) throw new AssertionError("insufficient cross-section coverage");
        System.out.println("crossSectionBoxes="+count+" missedCorners=0");
    }

    static boolean reference(double[] ray,double[] center) {
        double first=0, last=1;
        for(int i=0;i<3;i++){
            if(ray[i]==0){
                if(Math.abs(center[i])>=.5)return false;
            }else{
                double x=(center[i]-.5)/ray[i],y=(center[i]+.5)/ray[i];
                first=Math.max(first,Math.min(x,y));
                last=Math.min(last,Math.max(x,y));
            }
        }
        return first<last;
    }
    // 以新眼位为原点。实心格必须同时挡住矿物的八个角，边缘相切不计。
    static void checkWalls() {
        var random = new java.util.SplittableRandom(3311);
        double[] target = new double[3], wall = new double[3], ray = new double[3];
        int proved = 0;
        for (int n = 0; n < 200_000; n++) {
            double t = random.nextDouble(-.1, 1.1);
            for (int i = 0; i < 3; i++) {
                double eye = n % 4 == 0 ? .5 : random.nextDouble();
                target[i] = random.nextInt(-128,129) + .5 - eye;
                wall[i] = Math.floor(eye + t * target[i]) + .5 - eye;
            }
            if (!shadows(target[0],target[1],target[2],wall[0],wall[1],wall[2])) continue;
            if (java.util.Arrays.equals(target, wall)) throw new AssertionError("target as wall");
            for (int corner = 0; corner < 8; corner++) {
                for (int i = 0; i < 3; i++) ray[i] = target[i] + ((corner >> i) & 1) - .5;
                if (!reference(ray,wall)) throw new AssertionError("unblocked corner " + n);
            }
            proved++;
        }
        if (proved == 0) throw new AssertionError("no wall checked");
        System.out.println("new eye: tested=200000 proved=" + proved + " missedCorners=0");
    }

    public static void main(String[] args) {
        checkWalls();
        new Check().checkPlanes();
        var r=new java.util.SplittableRandom(310);
        double[] ray=new double[3],center=new double[3];
        int skips=0,missed=0;
        for(int n=0;n<3000000;n++){
            double t=r.nextDouble(-.02,1.02);
            for(int i=0;i<3;i++){
                ray[i]=((n>>i)&1)==0?r.nextDouble(-256,256):0;
                center[i]=ray[i]*t+(n%3==0?Math.copySign(.5,r.nextDouble(-1,1)):r.nextDouble(-.9,.9));
            }
            boolean proof=crosses(ray[0],ray[1],ray[2],center[0],center[1],center[2]);
            boolean actual=reference(ray,center);
            if(proof&&!actual)throw new AssertionError(n);
            if(proof)skips++;
            if(actual&&!proof)missed++;
        }
        System.out.println("samples=3000000 proved="+skips+" falseVeto=0 conservativeFallback="+missed);
        int groups = 0, hits = 0;
        double[] section = new double[3];
        for (int n = 0; n < 1_000_000; n++) {
            double t = n % 10 == 0 ? 1 : r.nextDouble();
            for (int i = 0; i < 3; i++) {
                ray[i] = r.nextDouble(-192, 192);
                section[i] = ray[i] + r.nextInt(16) - 7.5;
                center[i] = ray[i] * t + (n % 5 == 0 ? 1 : r.nextDouble(-2,2));
            }
            // Slab intersection with a unit radius box is independent of the cross-product test.
            double[] endpoint = {ray[0]/2,ray[1]/2,ray[2]/2};
            double[] hole = {center[0]/2,center[1]/2,center[2]/2};
            boolean exact = reference(endpoint,hole) || n % 5 == 0;
            boolean group = intersects(section[0],section[1],section[2],
                    center[0],center[1],center[2],8.500001,8.500001,8.500001);
            boolean cell = intersects(ray[0],ray[1],ray[2],center[0],center[1],center[2],1.000001,1.000001,1.000001);
            if (exact && (!group || !cell)) throw new AssertionError(n);
            // The actual changed cell may be anywhere in a line, slab or box of edits.
            double dx = r.nextInt(16)*.5, dy = r.nextInt(16)*.5, dz = r.nextInt(16)*.5;
            double x = center[0] + dx - r.nextInt((int)(2*dx)+1);
            double y = center[1] + dy - r.nextInt((int)(2*dy)+1);
            double z = center[2] + dz - r.nextInt((int)(2*dz)+1);
            boolean batch = intersects(ray[0],ray[1],ray[2],x,y,z,
                    dx+1.000001,dy+1.000001,dz+1.000001);
            boolean layer = intersects(section[0],section[1],section[2],x,y,z,
                    dx+8.500001,dy+8.500001,dz+8.500001);
            boolean column = intersects(section[0],0,section[2],x,0,z,
                    dx+8.500001,0,dz+8.500001);
            if (exact && (!batch || !layer || !column)) throw new AssertionError("batch " + n);
            if (!group) groups++;
            if (exact) hits++;
        }
        System.out.println("editSegments=1000000 exactOrBoundary="+hits+" missed=0");
    }
}
'''
with tempfile.TemporaryDirectory() as d:
 path=Path(d)/'Check.java';path.write_text(code, encoding='utf-8')
 subprocess.run(['java',path],check=True)

with tempfile.TemporaryDirectory() as d:
    subprocess.run(["javac", "-proc:none", "-d", d, "v/town/summer/sax/SectionOcclusion.java",
                    "tests/CheckSections.java"], check=True)
    subprocess.run(["java", "-cp", d, "town.summer.sax.CheckSections"], check=True)
