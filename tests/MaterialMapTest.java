import dev.spectralgi.BlockMaterial;
import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.DiffusionProfile;
import dev.spectralgi.api.Pigment;
import dev.spectralgi.api.LeafOptics;
import java.nio.IntBuffer;
import java.lang.reflect.Method;

/** Tests the exact material map generator in the mod jar without initializing Minecraft. */
public final class MaterialMapTest {
    static final Class<?> TYPE;
    static { try { TYPE=Class.forName("dev.spectralgi.MaterialMap"); } catch(Exception e) { throw new AssertionError(e); } }
    static Method method(String name, Class<?>... params) throws Exception {
        Method m=TYPE.getDeclaredMethod(name,params); m.setAccessible(true); return m;
    }
    static void check(boolean value,String why) { if(!value) throw new AssertionError(why); }
    static int tag(String sprite) throws Exception {
        return (int)method("defaultSpec",String.class).invoke(null,sprite)>>>8 & 255;
    }
    // Uses just the mod jar. The baker has no game classes or Fabric runtime.
    private static void diffusionWords() {
        double lo=DiffusionProfile.MIN_SCALE,hi=DiffusionProfile.MAX_SCALE;
        int wire=new DiffusionProfile(lo,.03125,hi,20./31,true).material();
        check(wire==0x4fe71f09,"custom chart wire code");
        check(new DiffusionProfile(hi,lo,lo,1,false).material()==0xf1c7fe09,"signed chart wire code");
        for(int m:new int[]{9,9|1<<8,9|7<<8|123<<16,0x4fe71f04,0x4fc01f09,0x4fe70709})
            check(DiffusionProfile.attached(m).isEmpty(),"non-profile word");
        for(double bad:new double[]{0,Math.nextDown(lo),Math.nextUp(hi),Double.NaN,Double.POSITIVE_INFINITY}) {
            try {
                new DiffusionProfile(.01,bad,.01,1,false);
                throw new AssertionError("illegal diffusion scale "+bad);
            } catch(IllegalArgumentException expected) {}
        }
        for(double bad:new double[]{-.01,1.0001,Double.NaN,Double.NEGATIVE_INFINITY}) {
            try {
                new DiffusionProfile(.01,.01,.01,bad,true);
                throw new AssertionError("illegal diffusion amount "+bad);
            } catch(IllegalArgumentException expected) {}
        }
        double e=0,w=0;
        for(int i=0;i<=32768;i++) {
            double x=i/32768.;
            var p=new DiffusionProfile(lo*Math.pow(2,7*x),hi*Math.pow(.5,7*x),
                    lo+(hi-lo)*x,x,(i&1)==0);
            int m=p.material();
            var d=DiffusionProfile.attached(m).orElseThrow();
            check(d.material()==m && d.masked()==p.masked(),"chart round trip");
            check(Pigment.SNOW.apply(m)==m && Pigment.attached(m)==Pigment.GENERIC,"profile vs pigment");
            e=Math.max(e,Math.max(Math.abs(d.red()/p.red()-1),Math.abs(d.green()/p.green()-1)));
            e=Math.max(e,Math.abs(d.blue()/p.blue()-1));
            w=Math.max(w,Math.abs(d.strength()-p.strength()));
        }
        System.out.printf(java.util.Locale.ROOT,"profile max scale error %.7f weight %.7f%n",e,w);
        check(e<.0443 && w<=.5/31+1e-14,"packed profile precision");
    }

    private static void words() {
        diffusionWords();
        for (boolean cutout : new boolean[]{false, true}) {
            int wool = BlockMaterial.vanilla("red_wool", cutout);
            check(Math.abs(MaterialTexture.sheen(wool)-.88f)<.002f && (wool & 255)==(cutout ? 4 : 0), "pile layer");
            int planks = BlockMaterial.vanilla("oak_planks", cutout);
            int log = BlockMaterial.vanilla("stripped_spruce_log", cutout);
            check(MaterialTexture.grainAxis(planks)==MaterialTexture.GrainAxis.U &&
                    (planks&255)==(cutout ? 4 : 0) && Math.abs(MaterialTexture.grain(planks)-.2f)<.002,"plank grain");
            check(MaterialTexture.grainAxis(log)==MaterialTexture.GrainAxis.V &&
                    (log&255)==(cutout ? 4 : 0) && Math.abs(MaterialTexture.grain(log)-.26f)<.002,"log grain");
            int leaves = BlockMaterial.vanilla("oak_leaves", cutout);
            check((leaves & 65535)==(cutout ? 260 : 0) && Pigment.attached(leaves)==Pigment.OAK, "leaf layer");
            check(LeafOptics.attached(leaves)==(cutout ? LeafOptics.OAK : LeafOptics.NONE), "oak profile");
            int birch = BlockMaterial.vanilla("birch_leaves", cutout);
            check(LeafOptics.attached(birch)==(cutout ? LeafOptics.BIRCH : LeafOptics.NONE), "birch profile");
            check(LeafOptics.attached(BlockMaterial.vanilla("cherry_leaves",cutout))==LeafOptics.NONE, "pink leaves");
            int snow = BlockMaterial.vanilla("snow", cutout);
            check((snow & 65535)==(cutout ? 4 : 265) && Pigment.attached(snow)==Pigment.SNOW, "snow layer");
            check(BlockMaterial.vanilla("blue_stained_glass", cutout)==0x3c44aa02, "dye medium");
            check(BlockMaterial.vanilla("ice", cutout)==6 && BlockMaterial.vanilla("glass", cutout)==1, "clear medium");
            check(BlockMaterial.vanilla("furnace_front_on", cutout)==0x11805, "masked emitter");
            check(BlockMaterial.vanilla("exposed_copper_bulb_lit_powered", cutout)==0x1405, "full emitter");
            check(BlockMaterial.vanilla("water_flow", cutout)==3, "water layer");
        }
    }

    public static void main(String[] args) throws Exception {
        words();
        check(tag("iron_block")==238 && tag("gold_block")==239 && tag("lightning_rod")==242,"vanilla metal tags");
        check(tag("waxed_oxidized_cut_copper")<230 && tag("weathered_copper")<230,"oxide");
        check(tag("deepslate_copper_ore")<230 && tag("gold_ore")<230,"rock matrix");
        Method material=method("defaultSpec",String.class);
        for(String id:new String[]{"glass","glass_pane_top","red_stained_glass","tinted_glass"})
            check(((int)material.invoke(null,id)&255)==255,"clear window "+id);
        int polished=(int)material.invoke(null,"ice")&255, frost=(int)material.invoke(null,"frosted_ice_1")&255;
        check(frost>0 && frost<polished && polished<255,"ice smoothness");
        Method finish=method("finish",String.class,boolean.class);
        for(String id:new String[]{"black_wool","pink_carpet","lime_wool"}) {
            int m=(int)finish.invoke(null,id,false);
            check(MaterialTexture.sheen(m)>.8 && (m&255)==0,"wool coverage "+id);
            check((int)finish.invoke(null,id,true)==0,"pack precedence "+id);
        }
        for(String id:new String[]{"moss_carpet","pale_moss_carpet","glass","stone","blue_terracotta"})
            check((int)finish.invoke(null,id,false)==0,"unexpected fabric "+id);
        for(String id:new String[]{"oak_log","stripped_oak_log_top","oak_log_top","crimson_stem","red_wool"})
            check(MaterialTexture.grain((int)finish.invoke(null,id,false))==0,"spurious grain "+id);
        for(String id:new String[]{"oak_planks","stripped_crimson_stem","stripped_oak_log"})
            check((int)finish.invoke(null,id,true)==0,"authored grain "+id);
        int base=Pigment.OAK.apply(4);
        int coated=MaterialTexture.withGrain(base,MaterialTexture.GrainAxis.U,.25f);
        int flipped=MaterialTexture.withGrain(coated,MaterialTexture.GrainAxis.V,.5f);
        check(MaterialTexture.sheen(flipped)==0 && Pigment.attached(flipped)==Pigment.OAK &&
                MaterialTexture.grainAxis(flipped)==MaterialTexture.GrainAxis.V,"grain metadata");
        check(MaterialTexture.withGrain(flipped,MaterialTexture.GrainAxis.NONE,0)==base,"grain detach");
        for(int m:new int[]{1,5,9,260,MaterialTexture.withSheen(4,.1f),0x00010000}) {
            try { MaterialTexture.withGrain(m,MaterialTexture.GrainAxis.U,1); throw new AssertionError("grain overwrote "+m); }
            catch(IllegalArgumentException ok) {}
        }
        for(float bad:new float[]{-.1f,Float.NaN,Float.POSITIVE_INFINITY,2}) {
            try { MaterialTexture.withGrain(0,MaterialTexture.GrainAxis.U,bad); throw new AssertionError("grain "+bad); }
            catch(IllegalArgumentException ok) {}
        }
        int decorated=MaterialTexture.withSheen(Pigment.OAK.apply(4),.75f);
        check(Pigment.attached(decorated)==Pigment.OAK && MaterialTexture.sheen(Pigment.SPRUCE.apply(decorated))>.74f,"pigment");
        check(MaterialTexture.withSheen(decorated,0)==Pigment.OAK.apply(4),"detach");
        for(int m:new int[]{1,3,4|256,9|256,0x73550000}) {
            try { MaterialTexture.withSheen(m,1); throw new AssertionError("overwrote "+m); }
            catch(IllegalArgumentException expected) {}
        }
        for(float t:new float[]{Float.NaN,-.01f,1.01f}) {
            try { MaterialTexture.withSheen(0,t); throw new AssertionError("accepted "+t); }
            catch(IllegalArgumentException expected) {}
        }
        Method pack=method("canonicalSpec",int.class);
        check((int)pack.invoke(null,0xfffeef22)==0xfffeff22,"reserved data in pack");
        check((int)pack.invoke(null,0x32a7e722)==0x32a7e722,"authored tint");
        Method gen=method("generate",String.class,int.class,int.class,int.class,int.class,int.class,
                          boolean.class,boolean.class,IntBuffer.class,IntBuffer.class,IntBuffer.class);
        IntBuffer a=IntBuffer.allocate(36),s=IntBuffer.allocate(36),n=IntBuffer.allocate(36);
        for(int i=0;i<36;i++) { a.put(i,0xff808080); s.put(i,0x12345678); n.put(i,0xabcdef01); }
        a.put(14,0xff0099ff);
        gen.invoke(null,"gold_ore",1,1,4,4,6,false,true,a,s,n);
        check((s.get(14)>>>8 & 255)==239 && (s.get(14)>>>16)==0xfffe,"metal inclusion");
        check((s.get(13)>>>8 & 255)<230,"stone around ore");
        for(int i=0;i<36;i++) check(n.get(i)==0xabcdef01,"authored normal changed");
        gen.invoke(null,"stone",1,1,4,4,6,true,false,a,s,n);
        check((s.get(14)>>>8 & 255)==239,"authored spec changed");
        check(n.get(13)!=0xffff8080 && n.get(0)==0xabcdef01 && s.get(0)==0x12345678,"relief or atlas bleed");
        for (String id : new String[]{"grass_block_top", "grass_block_side_overlay", "short_grass", "fern"}) {
            gen.invoke(null,id,1,1,4,4,6,false,true,a,s,n);
            boolean thin = !id.startsWith("grass_block_");
            for (int y=1; y<=4; ++y) for (int x=1; x<=4; ++x) {
                int channel = (s.get(y*6+x) >>> 16) & 255;
                check(channel>0 && (channel>65)==thin, "backing or thin leaf on "+id);
            }
        }
        Method emit=method("emits", IntBuffer.class,int.class,int.class,int.class,int.class,int.class);
        for(int i=0;i<s.capacity();++i) s.put(i,i%2==0?0xff00aa55:0x0000aa55);
        s.put(0,0xfe000000);
        check(!(boolean)emit.invoke(null,s,1,1,4,4,6),"transparent, opaque, or atlas bleed");
        s.put(28,0x01000000);
        check((boolean)emit.invoke(null,s,1,1,4,4,6),"dim LabPBR lamp");
        Method profile=method("diffusionProfile",String.class);
        for(String id:new String[]{"snow","packed_ice","blue_ice","honeycomb_block","calcite"})
            check((int)profile.invoke(null,id)>0,"no diffusion "+id);
        for(String id:new String[]{"ice","frosted_ice_3","snowy_grass","stone","glass","honey_block_top"})
            check((int)profile.invoke(null,id)==0,"incorrect solid profile "+id);
        Method diffusion=method("hasDiffusion",IntBuffer.class,int.class,int.class,int.class,int.class,int.class);
        for(int i=0;i<36;i++)s.put(i,0xff410001);
        s.put(0,0xffff0000); s.put(7,0xffffe600);
        check(!(boolean)diffusion.invoke(null,s,1,1,4,4,6),"SSS bleed or conductor");
        s.put(28,0xff420000);
        check((boolean)diffusion.invoke(null,s,1,1,4,4,6),"SSS threshold");
        System.out.println("PASS generated and authored materials");
    }
}
