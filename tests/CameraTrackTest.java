package dev.spectralgi;

import dev.spectralgi.api.CameraTrack;
import dev.spectralgi.api.CameraTrack.Curve;
import dev.spectralgi.api.CameraTrack.Key;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

public final class CameraTrackTest {
    private static void check(boolean ok,String what) { if(!ok) throw new AssertionError(what); }
    private static void near(double x,double y,double e) { check(Math.abs(x-y)<e,x+" != "+y); }
    private static void rejects(String data) {
        try { CameraTrack.parse(data); }
        catch(IllegalArgumentException ok) { return; }
        throw new AssertionError("accepted "+data);
    }
    private static double dot(float[] c,int a,int b) {
        return c[a]*c[b]+c[a+1]*c[b+1]+c[a+2]*c[b+2];
    }
    private static void basis(Key key) {
        float[] c=new float[32];
        Arrays.fill(c,-1);
        key.apply(c,key.x()-.375,key.z()+.25);
        near(c[0],.375,1.e-6);
        near(c[2],-.25,1.e-6);
        for(int i=3;i<=9;i+=3) for(int j=3;j<=9;j+=3) near(dot(c,i,j),i==j?1:0,3.e-7);
        near(c[9],c[7]*c[5]-c[8]*c[4],2.e-7);
        near(c[10],c[8]*c[3]-c[6]*c[5],2.e-7);
        near(c[11],c[6]*c[4]-c[7]*c[3],2.e-7);
        near(Math.toDegrees(2*Math.atan(c[12])),key.fov(),1.e-5);
        for(int i=13;i<c.length;i++) check(c[i]==-1,"clobbered frame");
        Key pose=Key.fromCamera(1.25,c,key.x()-.375,key.z()+.25);
        var replay=CameraTrack.parse(pose.line()).at(1.25);
        var result=new float[13];
        replay.apply(result,key.x()-.375,key.z()+.25);
        for(int i=0;i<13;i++) near(result[i],c[i],3.e-7);
    }
    public static void main(String[] args) {
        var empty=CameraTrack.parse("# empty");
        check(!empty.active() && empty.duration()==0,"empty track");
        String keys="0 0 70 0 179 0 45 179\n2 4 72 0 -179 10 60 -179\n5 10 72 3 -168 10 60 -156";
        var t=CameraTrack.parse("\ufeff# test\r\ncurve smooth\n"+keys+" # end");
        check(t.curve()==Curve.SMOOTH && t.duration()==5,"curve");
        check(CameraTrack.parse(t.source()).keys().equals(t.keys()),"round trip");
        near(t.at(1).x(),2,1.e-10);
        near(t.at(4).x(),8,1.e-10);
        near(t.at(3.5).pitch(),10,1.e-10);
        near(t.at(1.3).z(),0,1.e-10);
        near(t.at(2).yaw(),-179,1.e-10);
        near(t.at(-5).x(),0,1.e-10);
        near(t.at(12).x(),10,1.e-10);
        double left=(t.at(2).x()-t.at(1.999999).x())*1.e6;
        double right=(t.at(2.000001).x()-t.at(2).x())*1.e6;
        near(left,right,1.e-7);
        var linear=CameraTrack.parse("curve linear\n"+keys);
        near(linear.at(1).yaw(),180,1.e-10);
        near(linear.at(1).roll(),180,1.e-10);
        var held=CameraTrack.parse("curve hold\n"+keys);
        near(held.at(1.999).yaw(),179,1.e-10);
        near(held.at(2).yaw(),-179,1.e-10);
        var old=CameraTrack.parse("2 8 20 8 0 0 80\n0 0 20 8 0 0 80");
        near(old.at(.5).x(),1.625,1.e-12);
        near(old.at(.5).roll(),0,1.e-10);
        var fixed=new CameraTrack(Curve.SMOOTH,List.of(new Key(3,1,2,3,0,0,45)));
        near(fixed.at(0).x(),1,1.e-10);
        for(int pitch:new int[]{-90,90}) {
            basis(new Key(0,1,2,3,45,pitch,60,-23));
            float[] c=new float[13];
            new Key(0,1,2,3,10,pitch,42,90).apply(c,0,0);
            c[3]=c[5]=0;
            near(Key.fromCamera(0,c,0,0).yaw(),0,1.e-10);
            c[8]=c[7]=c[6]=0;
            try { Key.fromCamera(0,c,0,0); throw new AssertionError("missing right vector"); }
            catch(IllegalArgumentException ok) {}
        }
        Random rng=new Random(9);
        for(int k=0;k<3000;k++) {
            basis(new Key(0,29999999.125,80,-29999999.875,rng.nextDouble()*720-360,
                    rng.nextDouble()*180-90,rng.nextDouble()*160+10,rng.nextDouble()*360-180));
            var key=t.at(rng.nextDouble()*5);
            check(key.pitch()>=0 && key.pitch()<=10 && key.fov()>=45 && key.fov()<=60,"overshoot");
        }
        for(String data:new String[]{"0 1",keys+"\n2 4 70 0 0 0 50","curve weird\n"+keys,
                "0 0 70 NaN 0 0 40","0 0 70 0 0 91 50","0 0 70 0 0 0 180",
                "-1 0 70 0 0 0 40","0 0 70 0 0 0 40 Infinity",keys+"\ncurve linear"}) rejects(data);
        System.out.println("PASS roll basis, yaw wrap, exact holds, uneven times, legacy Catmull-Rom, camera parsing");
    }
}
