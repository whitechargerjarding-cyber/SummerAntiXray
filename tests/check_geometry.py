"""Validate rejection witnesses against an independent, unshrunk slab oracle."""
from pathlib import Path
import subprocess, tempfile
src=Path('v/town/summer/sax/Sight.java').read_text()
impl=src[src.index('    private static boolean crosses'):src.index('    public boolean ray')]
code='class Check {\n'+impl+'''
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
    public static void main(String[] args) {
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
    }
}
'''
with tempfile.TemporaryDirectory() as d:
 path=Path(d)/'Check.java';path.write_text(code)
 subprocess.run(['java',path],check=True)
