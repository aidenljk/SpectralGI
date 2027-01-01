import dev.spectralgi.*;
import dev.spectralgi.api.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Black-box SDK tests. No game, Fabric Loader, source compiler or local pack directory is required. */
public final class GraphicsProgramTest {
    static final int W=64,H=40,N=W*H;
    static final String HEADER="spectralgi 1\n";
    static final String FILTER="""
            emission = value * .8
            bsdf = .75 + 0 * angle.y
            spectrum = .5 + 0 * lambda
            """;
    static GraphicsProgram pack(String text) { return GraphicsProgram.compile(HEADER+text); }
    static void check(boolean v,String m) { if(!v) throw new AssertionError(m); }
    static void rejects(Runnable r,String what) {
        try { r.run(); } catch (RuntimeException e) { return; }
        throw new AssertionError("accepted "+what);
    }
    static ByteBuffer mem(int n) { return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder()); }
    static void close(double a,double b,double eps,String label) {
        if (!(Math.abs(a-b)<eps)) throw new AssertionError(label+" "+a+" vs "+b);
    }
    private static String deep(int nested) {
        return "10-(".repeat(nested)+"value"+")".repeat(nested);
    }
    private static void order(boolean host) {
        float[] c=new float[32];
        String a=deep(7), b=deep(6);
        // Seven right-nested subtractions occupy exactly eight slots.
        // Keep valid streams unchanged. A ninth live value needs a swap.
        var ok=pack("post=1+("+b+")").apply(c);
        check(!Arrays.equals(ok,pack("post=("+b+")+1").apply(c)),"stable source order");
        var swapped=pack("post=1+("+a+")").apply(c);
        check(Arrays.equals(swapped,pack("post=("+a+")+1").apply(c)),"stack order");
        for(String op:new String[]{"min","max","dot"}) {
            var x=pack("post="+op+"(value,"+a+")").apply(c);
            check(Arrays.equals(x,pack("post="+op+"("+a+",value)").apply(c)),"symmetric "+op);
        }
        for(String op:new String[]{"pow","step","cross"})
            rejects(()->pack("post="+op+"(value,"+a+")"),"argument order of "+op);
        rejects(()->pack("post="+deep(8)),"cannot reverse subtraction");
        String v="vec3(5,"+a+","+b+")";
        var vector=pack("post="+v).apply(c);
        check(Arrays.equals(vector,pack("post=vec3("+a+","+b+",5).zxy").apply(c)),"vector restore");
        check(Arrays.equals(vector,GraphicsProgram.embedded(vector).apply(c)),"reordered archive");
        check(pack("post=-"+v+"+1".repeat(24)).apply(c).length==136+80*4,"80 words including swizzle");
        rejects(()->pack("post="+v+"+1".repeat(25)),"swizzle must fit in the stage");
        if(host) {
            float[] pixels={3,2,5};
            NativeBridge.programPost(vector,pixels,1,1);
            check(Arrays.equals(pixels,new float[]{5,7,3}),"native argument order");
        }
    }

    private static void composition(boolean host) {
        float[] c=new float[32];
        String first="let gain=2\npost=value*gain\nsensor=value*.5\nsnow=value*.75";
        String second="let gain=1\npost=value+gain*tap(uv+texel)\nsensor=value+curve(lambda,400,100,1,.5,.1)";
        var a=pack(first);
        var b=pack(second);
        var program=pack(first+"\n  --- # new local bindings\n\ufeff"+HEADER+second);
        var flat=pack("post=value*2+1*tap(uv+texel)\nsnow=value*.75\nsensor=value*.5+curve(lambda,400,100,1,.5,.1)");
        var words=program.apply(c);
        check(Arrays.equals(words,flat.apply(c)),"file composition");
        check(flat.fingerprint().equals(program.fingerprint()),"fingerprint after linking");
        check(program.usage().stream().mapToInt(u->1+u.instructions()+u.tableWords()).sum()+1==program.wordCount(),
                "word budget");
        var sensor=program.usage().stream().filter(u->u.stage()==GraphicsProgram.Stage.SENSOR).findFirst().orElseThrow();
        check(sensor.instructions()==6 && sensor.temporaries()==2 && sensor.tableWords()==1,"curve usage");
        check(Arrays.equals(words,a.andThen(b).apply(c)),"API composition");
        check(Arrays.equals(words,GraphicsProgram.embedded(words).apply(c)),"linked curve round trip");
        check(program.readsPostImage() && program.requiresSpectralWalk(),"linked requirements");
        check(!Arrays.equals(a.overlay(b).apply(c),words),"replacement and composition");
        var plain=program.andThen(pack("post=1"));
        check(!plain.readsPostImage() && program.readsPostImage(),"dropped tap");
        check(plain.andThen(GraphicsProgram.EMPTY)==plain && GraphicsProgram.EMPTY.andThen(plain)==plain,"empty link");
        var deep=pack("post="+deep(7));
        check(Arrays.equals(deep.andThen(pack("post=1+value")).apply(c),pack("post=("+deep(7)+")+1").apply(c)),
                "rescheduled linked stage");
        rejects(()->deep.andThen(pack("post=1-value")),"cannot reorder linked subtraction");
        var longStage=pack("sky=value"+"+1".repeat(20));
        rejects(()->longStage.andThen(pack("sky=value+value")),"linked length");
        rejects(()->pack("let t=2\nsky=t\n---\n"+HEADER+"sky=t"),"binding leaked across separator");
        rejects(()->pack("sky=value\n---\npost=value"),"missing header");
        rejects(()->pack("sky=value\n---"),"incomplete edit");
        rejects(()->pack("post=value\n---\n"+HEADER+"post=value\npost=value"),"duplicate in second file");
        if(host) {
            float[] pixels={1,2,3,4,5,6};
            NativeBridge.programPost(words,pixels,2,1);
            check(Arrays.equals(pixels,new float[]{6,9,12,12,15,18}),"tap sees original image");
        }
    }

    static void parser() {
        order(false);
        composition(false);
        for (String s:new String[]{"","spectralgi 2","spectralgi 1\nunknown=1","spectralgi 1\npost=dir",
                HEADER+"cloud=lambda",HEADER+"cloud=position",HEADER+"normal=lambda",HEADER+"sky=1+1e80",HEADER+"sky=pow(1)",HEADER+"albedo=.x",
                HEADER+"let k=lambda\nbsdf=k",HEADER+"post=1\npost=2",HEADER+"post=uv.xy",
                HEADER+"post=uv.q",HEADER+"post=1"+"\0",HEADER+"post=1"+"+1".repeat(60),
                HEADER+"post="+"(".repeat(20000),HEADER+"post=1"+" ".repeat(65537),
                HEADER+"let a=b\nlet b=a",HEADER+"post=min(1,2,3)",HEADER+"post=value/",HEADER+"post=const", HEADER+"post=source", HEADER+"bsdf=blackbody(1200)",
                HEADER+"post=blackbody(1234)", HEADER+"phase=lambda", HEADER+"lights=position", HEADER+"water=uv",
                HEADER+"grain=lambda",HEADER+"grain=dir",HEADER+"grain=source", HEADER+"snow=dir", HEADER+"snow=lambda",
                HEADER+"streak=lambda",HEADER+"streak=albedo",HEADER+"precipitation=tag",
                HEADER+"precipitation=uv",HEADER+"precipitation=normal",HEADER+"rain_film=dir",
                HEADER+"rain_film=lambda",HEADER+"rain_film=tap(uv)",
                HEADER+"frost=angle",HEADER+"frost=lambda",HEADER+"frost=roughness",HEADER+"frost=tag",
                HEADER+"anisotropy=dir",HEADER+"anisotropy=angle",HEADER+"anisotropy=lambda",HEADER+"tag=tag",HEADER+"tag=angle",HEADER+"film=angle",HEADER+"film=position",HEADER+"conductor=dir",
                HEADER+"conductor=angle",HEADER+"sensor=roughness",HEADER+"sensor=tag",HEADER+"wavelength=tag",HEADER+"wavelength=depth",HEADER+"post=metal_id"})
            rejects(()->GraphicsProgram.compile(s),"invalid source");
        GraphicsProgram mixed=pack("post=1\nsky=1").overlay(pack("post=2\n# test\nkey=1"));
        check(mixed.stages().size()==3,"overlay");
        float[] c=new float[32];
        float[] first=mixed.apply(c), second=mixed.apply(first);
        check(first.length>128 && c.length==32 && Arrays.equals(first,second),"nonmutating install");
        check(GraphicsProgram.EMPTY.apply(first).length==128,"uninstall");
        GraphicsProgram all=pack("""
                let tint = vec3(1, .5, 0.24)
                sky = value * tint + max(0,dir.y)
                key = value * (1 + rain)
                albedo = albedo * (1 - .7 * leaf)
                roughness = max(.15,value - wetness)
                normal = normalize(value + vec3(.03,0,.08) * noise(position))
                f0 = mix(value, .04, metal)
                emission = value * uv.y
                bsdf = 1 - .15 * angle.x
                spectrum = exp(-pow((lambda - 555) / 80, 2))
                illuminant = mix(value,blackbody(2500),source.z * albedo.x * step(1,position.y) * max(0,normal.y))
                water = value * 1.1
                phase = .75
                index = value + .003 * exp(-lambda / 100)
                lights = vec3(2,1,1)
                tag = 255 * noise(position) * metal
                conductor = value + vec3(metal_id / 2550, 0, 0)
                film = vec3(120 + tag, 1.4 + 15000 / (lambda * lambda), 1)
                sensor = value * exp(-pow((lambda - 520) / 130, 2))
                wavelength = max(.01, blackbody(3400))
                cloud = value * vec3(.7 + .3 * uv.x, 1, 1)
                anisotropy = vec3(tag/255,0,albedo.z) * metal
                frost = mix(value, albedo.g, source.y * uv.x * normal.z * noise(position))
                rain_film = value * step(.25,source.x) * max(tag,uv.x)
                precipitation = value * (1 + dot(position,dir) * source.y)
                streak = mix(value,vec3(.8,.7,.6),source.x)
                glass_water = value * step(.5, albedo.g + source.x*max(normal.z,uv.y) + noise(position))
                pigment = mix(value, 2, leaf) * step(.5, tag + uv.x)
                grain = vec3(value.x * step(1,tag),uv.x,albedo.g + dot(position,normal))
                snow = vec3(value.x * step(1,tag),value.y,source.z)
                sheen = mix(value, .8 * noise(position), step(.4,uv.x) * step(3,tag))
                airglow = (.1+thunder)*max(0,dir.y)
                sky_bands = vec3(blackbody(5400),exp(-pow((lambda-558)/4,2)),.08)
                reflectance = mix(value, curve(lambda, 380, 100, .08, .1, .3, .35, .1), step(1,tag))
                proposal = max(.4,roughness)
                roulette = mix(.65,value,saturate(throughput - depth * .05))
                post = value * tint.bgr * (1-length(uv-vec3(.5,.5,0)))
                """);
        check(all.stages().size()==GraphicsProgram.Stage.values().length,"stages");
        check(all.stages().size()<Long.SIZE && all.stageBits()==(1L<<all.stages().size())-1 &&
                GraphicsProgram.EMPTY.stageBits()==0 && (int)all.stageBits()==all.stageMask(),"stage mask");
        var snow=pack("snow=vec3(value.x * step(1,tag),value.y,source.z)");
        check(snow.stageBits()==(1L<<35) && !snow.requiresSpectralWalk(),"snow stage");
        var grain=pack("grain=value");
        check(grain.stageBits()==(1L<<34) && !grain.requiresSpectralWalk(),"grain stage");
        var weather=pack("precipitation=value\nstreak=value\nrain_film=value");
        check(weather.stageBits()==(7L<<31) && !weather.readsPostImage() && !weather.requiresSpectralWalk(),"weather stage bits");
        var taps=weather.overlay(pack("post=tap(uv)"));
        var high=GraphicsProgram.embedded(taps.apply(c));
        var shoal=GraphicsProgram.embedded(pack("post=tap(uv)+water_path").apply(c));
        check(shoal.readsPostImage() && shoal.readsWaterPath() && !shoal.requiresSpectralWalk()
                && !high.readsWaterPath() && !shoal.overlay(pack("post=value")).readsWaterPath(),"optional water guide");
        rejects(()->pack("albedo=water_path"),"guide outside display");
        rejects(()->pack("post=water_path(value)"),"guide arity");
        check(high.stageBits()==((7L<<31)|(1L<<11)) && high.readsPostImage(),"weather and post archive");
        check(mixed.stageMask()==(3 | 1<<GraphicsProgram.Stage.POST.ordinal()),"overlay stage mask");
        for(String stage:new String[]{"spectrum","illuminant","water","phase","index","lights","film","conductor","sensor","wavelength","pigment","reflectance","sky_bands"})
            check(pack(stage+"=value").requiresSpectralWalk(),"dispatch "+stage);
        check(!pack("sky=value\npost=value\ncloud=value\nanisotropy=value\nsheen=value\nairglow=value").requiresSpectralWalk(),"unneeded packet dispatch");
        check(GraphicsProgram.embedded(c).isEmpty(),"legacy camera");
        StringBuilder big=new StringBuilder(HEADER);
        var vector=pack("post=vec3(-1, .25, 5e-1)").apply(c);
        int end=vector.length;
        check(end==pack("post=1").apply(c).length && vector[end-3]==-1 &&
                vector[end-2]==.25f && vector[end-1]==.5f,"literal vector");
        check(Arrays.equals(vector,GraphicsProgram.embedded(vector).apply(c)),"vector round trip");
        check(pack("post=vec3(-1, .25, 5e-1*value)").apply(c).length>end,"vector expression");
        rejects(()->pack("post=vec3(-1, .25, 5e-1*dir)"),"vector stage restriction");
        String expression="sin(value)"+"+1".repeat(39); // 80 instructions
        for(var stage: GraphicsProgram.Stage.values()) {
            if(stage.ordinal()>=GraphicsProgram.Stage.FROST.ordinal()) continue;
            big.append(stage.id()).append('=').append(expression).append('\n');
        }
        var before=GraphicsProgram.compile(big.toString());
        var limit=before.overlay(pack("frost=sin(value)"+"+1".repeat(34)));
        check(limit.apply(c).length==8192,"exact archive budget");
        check(GraphicsProgram.embedded(limit.apply(c)).stages().size()==25,"maximum program round trip");
        var overflow=pack("frost=value"+"+1".repeat(35));
        rejects(()->before.overlay(overflow),"oversized overlay");
        rejects(()->GraphicsProgram.compile(big+"frost="+expression),"oversized program");
        float[] encoded=all.apply(c);
        check(Arrays.equals(encoded,GraphicsProgram.embedded(encoded).apply(c)),"all-stage round trip");
        float[] merged=GraphicsProgram.embedded(encoded).overlay(pack("post=value")).apply(c);
        check(GraphicsProgram.embedded(merged).stages().equals(all.stages()),"overlay dropped a stage");
        curves(false);
    }
    static void environment(float[] full,boolean host) {
        var pack=GraphicsProgram.embedded(full);
        float[] extended=Environment.from(full).whitecaps(.75f).cloudRadius(9.5f).snapshot();
        check(extended.length==8224 && full.length==8192,"original program size with options");
        byte[] cells=new byte[PrecipitationField.SIZE];
        for(int i=0;i<cells.length;i++) cells[i]=(byte)(i%3);
        var field=new PrecipitationField(0,32,56,4,cells);
        float[] local=Environment.from(extended).precipitationField(field).snapshot();
        HeightFog fog = new HeightFog(.014f,-5,11,.65f);
        float[] thick=Environment.from(local).heightFog(fog).snapshot();
        float[] dry=Environment.from(extended).heightFog(fog).snapshot();
        check(thick.length==8576,"preserve v4 full pack with precipitation and height fog");
        var banks=Collections.nCopies(FogVolume.LIMIT,new FogVolume(4,5,6,1,2,3,.17f));
        float[] v8=Environment.from(thick).fogVolumes(banks).snapshot();
        check(v8.length==9472 && Arrays.equals(v8,pack.apply(v8)),"preserve v8 capacity");
        float[] v16=Environment.from(v8).snowCoating(new SnowCoating(.8f,80)).snapshot();
        check(v16.length==9474 && Arrays.equals(v16,pack.apply(v16)),"preserve v16 capacity");
        check(Arrays.equals(v8,Environment.from(v16).snowCoating(null).snapshot()),"remove snow");
        var air=new BubbleField(1,2,banks);
        float[] v32=Environment.from(v16).bubbles(air).snapshot();
        check(v32.length==10373 && Arrays.equals(v32,pack.apply(v32)),"preserve v32 capacity");
        check(Arrays.equals(v16,Environment.from(v32).bubbles(null).snapshot()),"remove bubbles");
        float[] max=Environment.from(v32).moonDiameter(1.25f).snapshot();
        check(Arrays.equals(v32,Environment.from(max).moonDiameter(Environment.LEGACY_MOON_DIAMETER).snapshot()),
                "restore legacy moon");
        check(Arrays.equals(max,Environment.from(full).moonDiameter(1.25f).whitecaps(.75f).cloudRadius(9.5f).bubbles(air)
                .snowCoating(new SnowCoating(.8f,80)).fogVolumes(banks).heightFog(fog)
                .precipitationField(field).snapshot()),"weather payload order");
        var rebase=Environment.from(max).translateEvents(10,-6);
        check(rebase.bubbles().volumes().getFirst().equals(new FogVolume(14,5,0,1,2,3,.17f)) &&
              rebase.fogVolumes().equals(rebase.bubbles().volumes()),"authored bubbles follow scene origin");
        check(Arrays.equals(max,rebase.translateEvents(-10,6).snapshot()),"restore original weather origin");
        check(Environment.from(max).bubbles().equals(air),"read back two full volume lists");
        check(Environment.from(v16).bubbles().equals(BubbleField.NONE),"legacy bubbles off");
        var supplied=new ArrayList<>(banks);
        var frozen=new BubbleField(0,0,supplied);
        supplied.clear();
        check(frozen.volumes().size()==FogVolume.LIMIT,"mutable input leaked");
        rejects(()->new BubbleField(Float.NaN,0),"nonfinite falls");
        rejects(()->new BubbleField(1,4.01f),"wake over limit");
        rejects(()->new BubbleField(1,1,Collections.nCopies(FogVolume.LIMIT+1,banks.getFirst())),"too many bubbles");
        float[] one=Environment.from(extended).bubbles(new BubbleField(1,0,List.of(banks.getFirst()))).snapshot();
        int start=Environment.parameterCount(extended);
        for(float[] change:new float[][]{{0,5},{1,Float.NaN},{2,.5f},{2,-1},{2,2},{2,129},{2,Float.POSITIVE_INFINITY},
                                         {3,Float.NaN},{6,.001f},{9,11}}) {
            float[] damaged=one.clone();
            damaged[start+(int)change[0]]=change[1];
            rejects(()->Environment.from(damaged),"malformed bubble record");
            if(host) rejects(()->NativeBridge.programPost(damaged,new float[3],1,1),"malformed native bubbles");
        }
        for(int size=0;size<10;size++) {
            float[] damaged=one.clone();
            damaged[Environment.FLOATS+2]=start-Environment.FLOATS+size;
            rejects(()->Environment.from(damaged),"truncated bubble payload");
            if(host) rejects(()->NativeBridge.programPost(damaged,new float[3],1,1),"native bubble overread");
        }
        check(max.length==Environment.MAX_CAMERA && Arrays.equals(max,pack.apply(max)),"all weather at capacity");
        for(float d:new float[]{Environment.EARTH_MOON_DIAMETER,4.01f,
                Environment.GAME_MOON_DIAMETER,Environment.VANILLA_MOON_DIAMETER,Environment.MAX_MOON_DIAMETER}) {
            float[] camera=Environment.from(max).moonDiameter(d).snapshot();
            check(Environment.moonDiameter(camera)==d,"lunar diameter round trip");
            if(host) NativeBridge.programPost(camera,new float[3],1,1);
        }
        for(float invalid:new float[]{0,.09f,6.51f,Float.NaN,Float.POSITIVE_INFINITY}) {
            rejects(()->Environment.from(v32).moonDiameter(invalid),"invalid lunar diameter");
            float[] damaged=Environment.from(extended).moonDiameter(.1f).snapshot();
            damaged[Environment.parameterCount(extended)]=invalid;
            rejects(()->Environment.from(damaged),"malformed lunar diameter");
            if(host) rejects(()->NativeBridge.programPost(damaged,new float[3],1,1),"malformed native lunar diameter");
        }
        check(Arrays.equals(thick,Environment.from(v8).fogVolumes(List.of()).snapshot()),"remove local fog");
        if(host) {
            float[] rgb={.1f,.3f,.5f};
            NativeBridge.programPost(max,rgb,1,1);
            check(Arrays.equals(rgb,new float[]{1,1,1}),"native pack at full camera size");
        }
        check(Arrays.equals(thick,Environment.from(dry).precipitationField(field).snapshot()),"weather order");
        check(Arrays.equals(dry,Environment.from(thick).precipitationField(null).snapshot()),"drop precipitation");
        check(Arrays.equals(local,Environment.from(thick).heightFog(null).snapshot()),"drop fog");
        check(Arrays.equals(thick,pack.apply(GraphicsProgram.EMPTY.apply(thick))),"rebind after fog");
        check(Environment.from(dry).heightFog().equals(fog) && Environment.from(local).heightFog()==null,"fog controls");
        for(float[] camera : new float[][]{dry,thick}) {
            if(host) {
                float[] rgb={.1f,.3f,.5f};
                NativeBridge.programPost(camera,rgb,1,1);
                check(Arrays.equals(rgb,new float[]{1,1,1}),"native fog pack offset");
            }
            int end=Environment.parameterCount(camera);
            for(float[] invalid:new float[][]{{0,Float.NaN},{0,0},{0,11},{1,1000001},{2,.009f},{3,.981f}}) {
                float[] damaged=camera.clone();
                damaged[end-4+(int)invalid[0]]=invalid[1];
                rejects(()->GraphicsProgram.embedded(damaged),"invalid fog");
                if(host) rejects(()->NativeBridge.programPost(damaged,new float[3],1,1),"invalid native fog");
            }
            float[] partial=Arrays.copyOf(camera,end-1);
            rejects(()->GraphicsProgram.embedded(partial),"truncated fog");
            if(host) rejects(()->NativeBridge.programPost(partial,new float[3],1,1),"truncated native fog");
        }
        check(Arrays.equals(extended,Environment.from(local).precipitationField(null).snapshot()),"remove field");
        check(Arrays.equals(local,pack.apply(GraphicsProgram.EMPTY.apply(local))),"reapply after field");
        if(host) {
            float[] rgb={.1f,.3f,.5f};
            NativeBridge.programPost(local,rgb,1,1);
            check(Arrays.equals(rgb,new float[]{1,1,1}),"native field offset");
        }
        for(int i:new int[]{129,130,160,161,162,163,164,165,166,507}) {
            float[] malformed=local.clone();
            malformed[i]=i>=166?3f:2.e8f;
            rejects(()->GraphicsProgram.embedded(malformed),"field "+i);
            if(host) rejects(()->NativeBridge.programPost(malformed,new float[3],1,1),"native field "+i);
        }
        check(Environment.from(full).whitecaps()==0,"changed old capture");
        check(Environment.from(extended).whitecaps()==.75f,"new environment");
        check(Environment.from(extended).cloudRadius()==9.5f,"cloud radius");
        check(Environment.from(full).cloudRadius()==0 && Environment.from(full).cloudIce()==-1,"legacy cloud profile");
        float[] solid=Environment.from(extended).cloudIce(.375f).snapshot();
        check(solid.length==extended.length && Environment.from(solid).cloudIce()==.375f,"ice fraction");
        check(Environment.from(solid).cloudRadius()==0 && Environment.from(extended).cloudIce()==-1,"exclusive phase");
        check(Arrays.equals(extended,Environment.from(solid).cloudRadius(9.5f).snapshot()),"liquid restore");
        check(Arrays.equals(solid,pack.apply(GraphicsProgram.EMPTY.apply(solid))),"ice damaged full pack");
        for(float bad:new float[]{-1,-.1f,1.0001f,Float.NaN,Float.POSITIVE_INFINITY})
            rejects(()->Environment.from(full).cloudIce(bad),"invalid ice fraction");
        for(float endpoint:new float[]{0,1}) {
            var edge=Environment.from(extended).cloudIce(endpoint).snapshot();
            check(Environment.from(edge).cloudIce()==endpoint,"cloud endpoint "+endpoint);
            check(Arrays.equals(edge,GraphicsProgram.embedded(edge).apply(edge)),"ice archive endpoint");
            if(host) NativeBridge.programPost(edge,new float[3],1,1);
        }
        for(float bad:new float[]{-1,Math.nextUp(-2f),Math.nextDown(-3f),Float.NaN}) {
            float[] broken=solid.clone();
            broken[Environment.FLOATS+4]=bad;
            rejects(()->Environment.from(broken),"invalid cloud tag");
            if(host) rejects(()->NativeBridge.programPost(broken,new float[3],1,1),"native cloud tag");
        }
        if(host) NativeBridge.programPost(solid,new float[3],1,1);
        check(!Environment.from(full).convection(),"legacy convection");
        check(Arrays.equals(full,Environment.from(full).convection(false).snapshot()),"legacy convection opt out");
        var blowing=Environment.from(extended).convection(true).cloudDisplacement(1,2).cloudTravel(3).snapshot();
        check(Environment.from(blowing).convection(),"travel destroyed convection");
        check(Arrays.equals(blowing,pack.apply(GraphicsProgram.EMPTY.apply(blowing))),"convection damaged full pack");
        check(Arrays.equals(full,Environment.from(full).cloudRadius(0).snapshot()),"legacy cloud opt out");
        for(float bad:new float[]{Float.NaN,Float.POSITIVE_INFINITY,-1,1,5.99f,14.01f})
            rejects(()->Environment.from(full).cloudRadius(bad),"invalid radius");
        float[] plain=GraphicsProgram.EMPTY.apply(extended);
        check(plain.length==Environment.parameterCount(extended) && GraphicsProgram.embedded(plain).isEmpty(),
                "program removal damaged options");
        check(Arrays.equals(extended,pack.apply(plain)),"pack after environment");
        check(Arrays.equals(extended,GraphicsProgram.embedded(extended).apply(extended)),"option round trip");
        check(Arrays.equals(full,Environment.from(full).whitecaps(0).snapshot()),"legacy opt out");
        rejects(()->Environment.from(full).whitecaps(Float.NaN),"nonfinite strength");
        if(host) {
            float[] photo={.1f,.3f,.5f};
            NativeBridge.programPost(extended,photo,1,1);
            check(Arrays.equals(photo,new float[]{1,1,1}),"native option offset");
        }
        float[] moving=Environment.from(extended).cloudDisplacement(2097153.043,-7722334.7).snapshot();
        check(moving.length==extended.length && Arrays.equals(moving,pack.apply(GraphicsProgram.EMPTY.apply(moving))),
                "wind and full pack");
        if(host) {
            float[] photo={.1f,.3f,.5f};
            NativeBridge.programPost(moving,photo,1,1);
            check(Arrays.equals(photo,new float[]{1,1,1}),"native wind pack offset");
        }
        var trail=new dev.spectralgi.api.HullTrack(63,.4f,.25f,.8f, -1,2, 0,2, 1,3, 1,4);
        float[] boat=Environment.from(moving).hull(trail).snapshot();
        check(Arrays.equals(boat,pack.apply(GraphicsProgram.EMPTY.apply(boat))),"track and full pack");
        check(Arrays.equals(moving,Environment.from(boat).clearHull().snapshot()),"clear hull");
        if(host) {
            float[] photo={.1f,.3f,.5f};
            NativeBridge.programPost(boat,photo,1,1);
            check(Arrays.equals(photo,new float[]{1,1,1}),"native hull pack offset");
        }
        for(int i=139;i<=159;i++) {
            float[] bad=boat.clone();
            bad[i]=i==139?1.75f:2.e8f;
            rejects(()->GraphicsProgram.embedded(bad),"hull field "+i);
            if(host) rejects(()->NativeBridge.programPost(bad,new float[3],1,1),"native hull field "+i);
        }
        for(int i=134;i<=137;i++) {
            for(float v:new float[]{Float.NaN, Float.POSITIVE_INFINITY, -2e10f, (i%2==0 ? 2e10f : 513)}) {
                float[] bad=moving.clone();
                bad[i]=v;
                rejects(()->GraphicsProgram.embedded(bad),"wind offset "+i);
                if(host) rejects(()->NativeBridge.programPost(bad,new float[3],1,1),"native wind offset "+i);
            }
        }
        for(int index:new int[]{129,130,131,132,133,134,135,136,137,138,139,159,160}) {
            float[] bad=extended.clone();
            // -3 is now the all-smooth ice endpoint of the phase field.
            bad[index]=index==132?Math.nextDown(-3f):-3f;
            rejects(()->GraphicsProgram.embedded(bad),"option field "+index);
            if(host) rejects(()->NativeBridge.programPost(bad,new float[3],1,1),"native option field "+index);
        }
        float[] shortRecord=Arrays.copyOf(extended,Environment.parameterCount(extended)-1);
        rejects(()->Environment.from(shortRecord),"truncated extension");
        if(host) rejects(()->NativeBridge.programPost(shortRecord,new float[3],1,1),"truncated native option");
    }
    static void curves(boolean host) {
        for (String s : new String[]{"airglow=lambda", "airglow=source", "airglow=blackbody(2000)",
                "glass_water=dir", "glass_water=lambda", "glass_water=blackbody(5000)", "glass_water=tag",
                "sky_bands=dir", "sky_bands=tag", "sky_bands=uv", "sky_bands=depth",
                "sheen=angle", "sheen=lambda", "sheen=depth", "reflectance=angle", "reflectance=position", "reflectance=depth",
                "post=curve(lambda,0,1,0,1)", "post=curve(value,0,0,0,1)", "post=curve(value,0,-1,0,1)",
                "post=curve(value,0,1e-40,0,1)", "post=curve(value,0,1,1)", "post=curve(value,0,1,2,)",
                "post=curve(value,0,1,1e20,0)", "post=curve(value,1+2,1,0,1)", "post=curve(value,0,1,0,time)"})
            rejects(()->pack(s),s);
        String open="post=curve(value,0,1";
        float[] c=new float[32];
        float[] full=pack(open+",1".repeat(8048)+")").apply(c);
        check(full.length==8192 && Arrays.equals(full,GraphicsProgram.embedded(full).apply(c)),"full curve");
        environment(full,host);
        rejects(()->pack(open+",1".repeat(8049)+")"),"curve length");
        rejects(()->pack(open+",1".repeat(8048)+")+1"),"curve archive limit");
        var a=pack("let a=curve(value,-2,.5,2,-1,6,.8,5)\npost=a+1");
        var b=pack("sky=curve(dir.y,0,.5,3,7,.3)\nkey=vec3(.5,2,.3)");
        float[] merged=a.overlay(b).apply(c);
        check(Arrays.equals(merged,GraphicsProgram.embedded(merged).apply(c)),"curve overlay");
        var data=a.apply(c);
        for(int[] bad:new int[][]{{131,2},{133,2},{142,0},{142,-1},{143,1},{143,9},{143,100000},{149,1}}) {
            float[] e=data.clone();
            e[bad[0]]=bad[1];
            rejects(()->GraphicsProgram.embedded(e),"curve header or padding "+bad[0]);
            if(host) rejects(()->NativeBridge.programPost(e,new float[3],1,1),"native curve "+bad[0]);
        }
        for(int p:new int[]{142,143,144,147,148}) {
            float[] e=data.clone();
            e[p]=Float.NaN;
            rejects(()->GraphicsProgram.embedded(e),"nonfinite curve");
            if(host) rejects(()->NativeBridge.programPost(e,new float[3],1,1),"nonfinite native curve");
        }
        if(!host) return;
        float[] v={0,.25f,.5f,.75f,1,1.1f,2,3,4};
        NativeBridge.programPost(pack("post=curve(value,0,.25,1,3,4,6,8)+1").apply(c),v,3,1);
        check(Arrays.equals(v,new float[]{2,4,5,7,9,1,1,1,1}),"curve knots and zero extension");
        float[] f={.125f,.875f,.4f};
        NativeBridge.programPost(pack("post=curve(value,0,.25,1,3,4,6,8)").apply(c),f,1,1);
        close(f[0],2,1.e-6,"first interval");
        close(f[1],7,1.e-6,"word boundary");
        close(f[2],3.6,1.e-6,"inner interval");
    }
    static void verify() {
        curves(true);
        order(true);
        composition(true);
        float[] good=pack("post=value").apply(new float[32]);
        int[][] corrupt={{128,0},{129,2},{130,-1},{131,9},{132,GraphicsProgram.Stage.values().length},{133,17},{136,99},{136,22},{136,-1},{136,17},{136,10},{136,9},{136,50},{136,51}};
        for(var bad:corrupt) {
            float[] c=good.clone();
            c[bad[0]]=bad[1];
            rejects(()->GraphicsProgram.embedded(c),"embedded word "+bad[0]);
            rejects(()->NativeBridge.programPost(c,new float[3],1,1),"word "+bad[0]);
        }
        rejects(()->NativeBridge.programPost(Arrays.copyOf(good,good.length-1),new float[3],1,1),"tail");
        rejects(()->NativeBridge.programPost(good,new float[2],1,1),"short image");
        var c=pack("let x=vec3(3,2,1)\npost = value.bgr * x + uv + clamp(sin(pi*.5),0,1)").apply(new float[32]);
        float[] v={1,2,3,4,5,6};
        NativeBridge.programPost(c,v,2,1);
        float[] expected={10.25f,5.5f,2,19.75f,11.5f,5};
        for(int i=0;i<v.length;i++) close(v[i],expected[i],2.e-5,"host post");
        float[] powers={0,0,0};
        NativeBridge.programPost(pack("post=vec3(pow(-3,2),pow(-2,-3)+1,pow(-1,.5))").apply(c),powers,1,1);
        close(powers[0],9,.0001,"square"); close(powers[1],.875,.0001,"odd power");
        close(powers[2],0,.0001,"fractional negative base");
        float[] safe=pack("post = log(0)+sqrt(-1)+exp(100)+value/0+noise(-2)").apply(c);
        NativeBridge.programPost(safe,v,2,1);
        for(float value:v) check(Float.isFinite(value),"finite math");
    }
    static float[] camera() {
        float[] c=new float[32];
        c[1]=1.7f; c[4]=-1; c[6]=1; c[11]=-1; c[12]=.55f; c[13]=(float)W/H;
        c[15]=1; c[18]=25; c[23]=100; c[27]=1;
        return c;
    }
    static int[] display(float[] cam,int flags) {
        NativeBridge.render(0,W,H,cam,flags,4,0);
        var p=mem(4*N); NativeBridge.readback(p);
        int[] image=new int[N]; p.asIntBuffer().get(image);
        return image;
    }
    static void realtime() {
        NativeBridge.reset();
        NativeBridge.atlas(1,1,mem(4).putInt(0,-1));
        float[] c=camera(); c[4]=0; c[5]=1; c[11]=0; c[10]=1; c[17]=1;
        var sky=pack("sky=vec3(.2,.4,.8)\nkey=0");
        var grade=sky.overlay(pack("post=vec3(.5*uv.x,0,.5)")).andThen(pack("post=value*2"));
        for(int mode:new int[]{1,9,33}) {
            int[] a=display(sky.apply(c),mode);
            var linear=mem(16*N); NativeBridge.readLinear(linear);
            close(linear.getFloat(16*(N/2)+4),.4,.012,"sky");
            int[] b=display(grade.apply(c),mode);
            for(int i=0;i<N;i++) {
                check((b[i]>>>16&255)>220 && (b[i]>>>8&255)<2,"grade "+mode);
                check((a[i]>>>8&255)>130,"raw");
            }
            check((b[W-1]&255)-(b[0]&255)>130,"uv");
            int[] d=display(pack("sky=.015\nkey=0").apply(c),mode);
            check((d[N/2]>>>8&255)<60,"changed program did not restart");
        }
    }
    static void sheet(ByteBuffer b,float y,float span,boolean floor) {
        for(int i=0;i<4;i++) b.putFloat(i>=2?span:-span).putFloat(y).putFloat((i==0||i==3)==floor?-span:span)
            .putFloat(.5f).putFloat(.5f).putInt(-1);
        b.putInt(floor?0:5|(24<<8));
    }
    static double estimate(GraphicsProgram shader,int mode,boolean cpu) throws Exception {
        var c=shader.apply(camera());
        float[] settings={0,1,1,1,0,8,1,0,0,1,0,0,1,0,.012f,.5f,0,7,mode,.05f,.75f,.3f,0};
        int samples=cpu?128:256;
        NativeBridge.offlineBegin(W,H,settings,c,null,true);
        var b=mem(16*N);
        if(cpu) {
            NativeBridge.offlineCpuSchedule(0,samples);
            NativeBridge.offlineCpuStart(6);
            try {
                long end=System.nanoTime()+45_000_000_000L;
                while(NativeBridge.offlineCpuPasses()<samples && System.nanoTime()<end) Thread.sleep(10);
            } finally { NativeBridge.offlineCpuStop(); }
            NativeBridge.offlineCpuRead(b,null,null,null);
        } else {
            int step=mode<2?16:1;
            for(int i=0;i<samples;i+=step) NativeBridge.offlineRender(step,0,0,W,H);
            NativeBridge.offlineRead(b,null,null,null,null);
        }
        double sum=0;
        for(int i=0;i<N;i++) {
            float count=b.getFloat(16*i+12);
            check(count>0,"empty film");
            sum+=b.getFloat(16*i+4)/count;
        }
        return sum/N;
    }
    static void transport() throws Exception {
        NativeBridge.offlineReset();
        NativeBridge.offlineAtlas(1,1,mem(4).putInt(0,0xffbcbcbc));
        var mesh=mem(200);
        sheet(mesh,0,10,true); sheet(mesh,3,1.4f,false);
        NativeBridge.offlineSection(0,0,0,mesh.flip(),2);
        double base=estimate(GraphicsProgram.EMPTY,0,false);
        var filter=pack(FILTER);
        double scaled=estimate(filter,0,false)/base;
        double cpu=estimate(filter,0,true)/base;
        var q=pack("proposal=.72\nroulette=.65");
        double proposal=estimate(q,0,false)/base;
        double black=estimate(pack("albedo=0\nf0=.0001\nroughness=1"),0,false)/base;
        System.out.printf(Locale.ROOT,"base %.6f filtered GPU %.5f CPU %.5f proposal %.5f black %.6f%n",
                base,scaled,cpu,proposal,black);
        check(base>.1 && black<.04,"material edit");
        close(scaled,.3,.009,"transmission GPU"); close(cpu,.3,.009,"transmission CPU");
        close(proposal,1,.016,"proposal and RR");
        if(Boolean.getBoolean("all")) for(int mode:new int[]{1,2,3,4,5,7,6}) {
            double ratio=estimate(filter.overlay(q),mode,false)/base;
            System.out.printf(Locale.ROOT,"mode %d filtered %.5f%n",mode,ratio);
            close(ratio,.3,mode==6?.04:.017,"mode "+mode);
        }
    }
    public static void main(String[] args) throws Exception {
        parser();
        if(Boolean.getBoolean("parser")) { System.out.println("PASS compiler"); return; }
        NativeBridge.load();
        try {
            verify(); realtime(); transport();
            System.out.println("PASS graphics packs");
        } finally { NativeBridge.offlineClose(); NativeBridge.close(); }
    }
}
