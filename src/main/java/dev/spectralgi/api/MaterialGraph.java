package dev.spectralgi.api;

import java.nio.IntBuffer;
import java.util.*;

/**
 * A reusable material evaluated at atlas load, before the first ray. Connections are scalar.
 * A graph cannot read its own output or a neighbouring sprite. Instances share immutable code.
 * Camera, light and wavelength-dependent work belongs to {@link GraphicsProgram}.
 */
public final class MaterialGraph {
    /** Colour channels are sRGB bytes divided by 255. LUMINANCE decodes sRGB first. */
    public enum Input {
        U, V, RED, GREEN, BLUE, ALPHA, LUMINANCE, ROUGHNESS, OCCLUSION, HEIGHT, NORMAL_X, NORMAL_Y
    }

    /** Numeric outputs are unit values, except for a signed tangent-space normal. */
    public enum Output {
        ROUGHNESS, REFLECTANCE, POROSITY, SUBSURFACE, EMISSION, OCCLUSION, HEIGHT, NORMAL_X, NORMAL_Y
    }

    private enum Op { CONSTANT, PARAMETER, INPUT, ADD, MUL, MIN, MAX, ABS, FRACT, SIN, SMOOTH }
    private record Instruction(Op op, int a, int b, int source, float value, float other) {}
    private record Parameter(float value, float low, float high) {
        Parameter {
            if (!Float.isFinite(low) || !Float.isFinite(high) || !(value >= low && value <= high))
                throw new IllegalArgumentException("Invalid material parameter range");
        }
    }

    /** One edge in the expression graph. Scalar values are immutable. */
    public static final class Scalar {
        private final Builder owner;
        private final int index;
        private Scalar(Builder owner, int index) { this.owner = owner; this.index = index; }
        private Scalar unary(Op op) { return owner.node(op, index, -1, 0, 0, 0); }
        private Scalar binary(Op op, Scalar other) { return owner.node(op, index, owner.index(other), 0, 0, 0); }
        public Scalar add(Scalar x) { return binary(Op.ADD, x); }
        public Scalar add(float x) { return add(owner.constant(x)); }
        public Scalar multiply(Scalar x) { return binary(Op.MUL, x); }
        public Scalar multiply(float x) { return multiply(owner.constant(x)); }
        public Scalar min(Scalar x) { return binary(Op.MIN, x); }
        public Scalar max(Scalar x) { return binary(Op.MAX, x); }
        public Scalar abs() { return unary(Op.ABS); }
        public Scalar fract() { return unary(Op.FRACT); }
        /** Sine of an angle in radians. */
        public Scalar sin() { return unary(Op.SIN); }
        public Scalar complement() { return multiply(-1).add(1); }
        public Scalar smoothstep(float low, float high) {
            if (!Float.isFinite(low) || !Float.isFinite(high) || !(high > low))
                throw new IllegalArgumentException("Invalid smoothstep interval");
            return owner.node(Op.SMOOTH, index, -1, 0, low, high);
        }
        /** Linear interpolation. A weight outside [0,1] extrapolates. */
        public Scalar mix(Scalar other, Scalar weight) {
            return multiply(weight.complement()).add(other.multiply(weight));
        }
    }

    public static final class Builder {
        private final List<Instruction> code = new ArrayList<>();
        private final Map<Instruction, Scalar> common = new HashMap<>();
        private final LinkedHashMap<String, Parameter> parameters = new LinkedHashMap<>();
        private final EnumMap<Output, Integer> outputs = new EnumMap<>(Output.class);
        private int depth = -1, conductor = -1;

        private int index(Scalar s) {
            if (s == null || s.owner != this) throw new IllegalArgumentException("Disconnected material input");
            return s.index;
        }
        private Scalar node(Op op, int a, int b, int source, float value, float other) {
            Instruction expr = new Instruction(op, a, b, source, value, other);
            return common.computeIfAbsent(expr, key -> {
                if (code.size() >= 512) throw new IllegalArgumentException("Material exceeds 512 nodes");
                code.add(key);
                return new Scalar(this, code.size() - 1);
            });
        }
        public Scalar input(Input input) { return node(Op.INPUT, -1, -1, input.ordinal(), 0, 0); }
        public Scalar constant(float value) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("Nonfinite material value");
            return node(Op.CONSTANT, -1, -1, 0, value, 0);
        }
        public Scalar parameter(String name, float value, float low, float high) {
            if (name.isBlank() || parameters.containsKey(name)) throw new IllegalArgumentException("Invalid or duplicate parameter " + name);
            parameters.put(name, new Parameter(value, low, high));
            return node(Op.PARAMETER, -1, -1, parameters.size()-1, 0, 0);
        }
        public Builder output(Output name, Scalar value) {
            if (outputs.putIfAbsent(name, index(value)) != null)
                throw new IllegalArgumentException("Duplicate output " + name);
            return this;
        }
        /** Select a measured metal code 230..237, or 255 for a colour-derived metal. */
        public Builder conductor(int code) {
            if ((code < 230 || code > 237) && code != 255) throw new IllegalArgumentException("Unknown conductor");
            conductor = code;
            return this;
        }
        /**
         * Store the supplied height and derive a tangent-space normal. Depth is a fraction of a
         * sprite's span, independent of pixel resolution. Transparent cutout neighbours are excluded.
         */
        public Builder relief(Scalar height, Scalar depth) {
            int scale = index(depth);
            output(Output.HEIGHT, height);
            this.depth = scale;
            return this;
        }
        public MaterialGraph compile() {
            if (outputs.isEmpty() && conductor < 0) throw new IllegalArgumentException("No material outputs");
            if (outputs.containsKey(Output.POROSITY) && outputs.containsKey(Output.SUBSURFACE))
                throw new IllegalArgumentException("Porosity and subsurface share one channel");
            if (conductor >= 0 && (outputs.containsKey(Output.REFLECTANCE) || outputs.containsKey(Output.SUBSURFACE)))
                throw new IllegalArgumentException("A conductor cannot use a dielectric response");
            boolean x = outputs.containsKey(Output.NORMAL_X), y = outputs.containsKey(Output.NORMAL_Y);
            if (x != y || x && depth >= 0) throw new IllegalArgumentException("Choose one complete normal source");
            return new MaterialGraph(this);
        }
    }

    private final Instruction[] code;
    private final Parameter[] parameters;
    private final Map<String, Integer> indices;
    private final int[] ports;
    private final int depth, conductor;
    private final boolean spec, normal;
    private final Plan[] plans=new Plan[4];
    private MaterialGraph(Builder builder) {
        // Edges can only point backwards. Retain the subgraph reachable from a published channel.
        BitSet alive = new BitSet();
        for (int i : builder.outputs.values()) alive.set(i);
        if (builder.depth >= 0) alive.set(builder.depth);
        for (int i = builder.code.size()-1; i >= 0; --i) if (alive.get(i)) {
            var n = builder.code.get(i);
            if (n.a >= 0) alive.set(n.a);
            if (n.b >= 0) alive.set(n.b);
        }
        int[] remap = new int[builder.code.size()];
        code = new Instruction[alive.cardinality()];
        for (int i = 0, k = 0; i < remap.length; ++i) if (alive.get(i)) {
            Instruction n = builder.code.get(i);
            remap[i] = k;
            code[k++] = new Instruction(n.op, n.a < 0 ? -1 : remap[n.a], n.b < 0 ? -1 : remap[n.b],
                                        n.source, n.value, n.other);
        }
        ports = new int[Output.values().length];
        Arrays.fill(ports, -1);
        builder.outputs.forEach((o, i) -> ports[o.ordinal()] = remap[i]);
        depth = builder.depth >= 0 ? remap[builder.depth] : -1;
        conductor = builder.conductor;
        spec = conductor >= 0 || builder.outputs.keySet().stream().anyMatch(o -> o.ordinal() <= Output.EMISSION.ordinal());
        normal = builder.outputs.keySet().stream().anyMatch(o -> o.ordinal() > Output.EMISSION.ordinal());
        parameters = builder.parameters.values().toArray(Parameter[]::new);
        var names = new LinkedHashMap<String, Integer>();
        for (var name : builder.parameters.keySet()) names.put(name, names.size());
        indices = Collections.unmodifiableMap(names);
        for(int mask=1;mask<=3;mask++) plans[mask]=plan(mask);
    }

    private record Plan(int[] fixed,int[] row,int[] column,int[] pixel,int[] broadcast,int[] cache,boolean a,boolean s,boolean n) {}

    // Protecting a pack's supplied plane removes the unused branch of the
    // graph too. Classify each remaining instruction by the coordinates
    // it depends on. A uniform instance parameter never varies per texel.
    private Plan plan(int mask) {
        var live=new BitSet();
        for(int i=0;i<ports.length;i++) {
            int plane=i<=Output.EMISSION.ordinal()?1:2;
            if((plane&mask)!=0 && ports[i]>=0) live.set(ports[i]);
        }
        if((mask&2)!=0 && depth>=0) live.set(depth);
        BitSet boundary=(BitSet)live.clone();
        for(int i=code.length-1;i>=0;i--) if(live.get(i)) {
            var t=code[i];
            if(t.a>=0) live.set(t.a);
            if(t.b>=0) live.set(t.b);
        }
        var buckets=new BitSet[]{new BitSet(),new BitSet(),new BitSet(),new BitSet()};
        int[] axes=new int[code.length];
        boolean a=false,s=(mask&1)!=0,n=(mask&2)!=0;
        for(int i=live.nextSetBit(0);i>=0;i=live.nextSetBit(i+1)) {
            var t=code[i];
            int varying=(t.a<0?0:axes[t.a])|(t.b<0?0:axes[t.b]);
            if(t.op==Op.INPUT) {
                var input=INPUTS[t.source];
                varying=input==Input.U?1:input==Input.V?2:3;
                switch(input) {
                    case RED,GREEN,BLUE,ALPHA,LUMINANCE -> a=true;
                    case ROUGHNESS -> s=true;
                    case NORMAL_X,NORMAL_Y,OCCLUSION,HEIGHT -> n=true;
                    default -> {}
                }
            }
            // Only final outputs and operands of per-pixel instructions
            // cross the boundary of a one-dimensional subgraph. Keep its
            // intermediate nodes out of the persistent column cache.
            if(varying==3) {
                if(t.a>=0) boundary.set(t.a);
                if(t.b>=0) boundary.set(t.b);
            }
            axes[i]=varying;
            buckets[varying].set(i);
        }
        int[] rows=buckets[2].stream().toArray(),columns=buckets[1].stream().toArray();
        buckets[2].and(boundary);
        buckets[1].and(boundary);
        return new Plan(buckets[0].stream().toArray(),rows,columns,buckets[3].stream().toArray(),
                        buckets[2].stream().toArray(),buckets[1].stream().toArray(),a,s,n);
    }

    public int nodeCount() { return code.length; }
    public Set<String> parameters() { return indices.keySet(); }
    public Instance instance() {
        float[] values = new float[parameters.length];
        for (int i = 0; i < values.length; ++i) values[i] = parameters[i].value;
        return new Instance(values, false);
    }

    /** Changing a parameter creates a new instance. No per-frame state or game objects are retained. */
    public final class Instance {
        private final float[] values;
        private final boolean override;
        private Instance(float[] values, boolean override) { this.values = values; this.override = override; }
        public MaterialGraph parent() { return MaterialGraph.this; }
        public Instance with(String name, float value) {
            Integer i = indices.get(name);
            if (i == null || !(value >= parameters[i].low && value <= parameters[i].high))
                throw new IllegalArgumentException("Unknown parameter or value out of range for " + name);
            float[] next = values.clone();
            next[i] = value;
            return new Instance(next, override);
        }
        /** By default a supplied _s or _n map protects its entire plane. Only named output channels are ever written. */
        public Instance overrideAuthored(boolean enabled) { return new Instance(values, enabled); }
        public boolean writes(Output port, boolean authored) {
            return (override || !authored) && ports[port.ordinal()] >= 0;
        }
        public void bake(MaterialTexture map) {
            bake(map.width(), map.height(), 0, map.width(), map.authoredSpecular(), map.authoredNormal(),
                 IntBuffer.wrap(map.albedo()), IntBuffer.wrap(map.specular()), IntBuffer.wrap(map.normal()));
        }
        /** Writes directly to a strided atlas region. All offsets are in RGBA words. Positions are unchanged. */
        public void bake(int w, int h, int base, int stride, boolean hasS, boolean hasN, IntBuffer a, IntBuffer s, IntBuffer n) {
            boolean ws = spec && (override || !hasS), wn = normal && (override || !hasN);
            if (!ws && !wn) return;
            if (w <= 0 || h <= 0 || base < 0 || stride < w || (long)(h-1)*stride+base+w > Math.min(a.limit(), Math.min(s.limit(), n.limit()))
                    || (ws && s.isReadOnly()) || (wn && n.isReadOnly()))
                throw new IllegalArgumentException("Invalid material region");
            run(w, h, base, stride, ws, wn, a, s, n, values);
        }
    }

    private static final Input[] INPUTS = Input.values();
    private static final float[] LINEAR = new float[256];
    private static final int SPAN = 128;
    static {
        for (int i=0; i<256; i++) {
            double c = i/255.;
            LINEAR[i] = (float)(c <= .04045 ? c/12.92 : Math.pow((c+.055)/1.055,2.4));
        }
    }
    private static float unit(float v) { return v > 0 ? Math.min(v, 1) : 0; }
    private static int byteValue(float v) { return Math.round(unit(v)*255); }
    private static int normalByte(float v) { return byteValue(.5f + .5f*v); }
    private static float sample(Input input, int x, int y, int w, int h, int a, int s, int n) {
        return switch (input) {
            case U -> (x+.5f)/w;
            case V -> (y+.5f)/h;
            case RED -> (a&255)/255f;
            case GREEN -> (a>>>8&255)/255f;
            case BLUE -> (a>>>16&255)/255f;
            case ALPHA -> (a>>>24)/255f;
            case LUMINANCE -> .2126f*LINEAR[a&255] + .7152f*LINEAR[a>>>8&255] + .0722f*LINEAR[a>>>16&255];
            case ROUGHNESS -> (255-(s&255))/255f;
            case OCCLUSION -> (n>>>16&255)/255f;
            case HEIGHT -> (n>>>24)/255f;
            case NORMAL_X -> (n&255)*(2f/255)-1;
            case NORMAL_Y -> (n>>>8&255)*(2f/255)-1;
        };
    }

    // Interpret once per horizontal span. Each common subexpression computes one scratch vector.
    private void evaluate(int[] schedule,int x, int y, int w, int h, int count, int[] a, int[] s, int[] n,
                          float[] params, float[][] f) {
        for (int j:schedule) {
            Instruction t = code[j];
            float[] dst = f[j], p = t.a < 0 ? null : f[t.a], q = t.b < 0 ? null : f[t.b];
            switch (t.op) {
                case CONSTANT -> Arrays.fill(dst, 0, count, t.value);
                case PARAMETER -> Arrays.fill(dst, 0, count, params[t.source]);
                case INPUT -> {
                    Input input = INPUTS[t.source];
                    for (int i=0; i<count; i++) dst[i] = sample(input, x+i, y, w, h, a[i], s[i], n[i]);
                }
                case ADD -> { for (int i=0; i<count; i++) dst[i] = p[i]+q[i]; }
                case MUL -> { for (int i=0; i<count; i++) dst[i] = p[i]*q[i]; }
                case MIN -> { for (int i=0; i<count; i++) dst[i] = Math.min(p[i],q[i]); }
                case MAX -> { for (int i=0; i<count; i++) dst[i] = Math.max(p[i],q[i]); }
                case ABS -> { for (int i=0; i<count; i++) dst[i] = Math.abs(p[i]); }
                case FRACT -> { for (int i=0; i<count; i++) dst[i] = p[i]-(float)Math.floor(p[i]); }
                case SIN -> { for (int i=0; i<count; i++) dst[i] = (float)Math.sin(p[i]); }
                case SMOOTH -> {
                    for (int i=0; i<count; i++) {
                        float k = unit((p[i]-t.value)/(t.other-t.value));
                        dst[i] = k*k*(3-2*k);
                    }
                }
            }
        }
    }

    private void run(int w, int h, int base, int stride, boolean ws, boolean wn, IntBuffer albedo, IntBuffer specular,
                     IntBuffer normals, float[] params) {
        int[] a = new int[SPAN], s = new int[SPAN], n = new int[SPAN];
        Plan job=plans[(ws?1:0)|(wn?2:0)];
        float[][] f = new float[code.length][];
        for(int[] schedule:new int[][]{job.fixed,job.row,job.column,job.pixel})
            for(int j:schedule) f[j]=new float[SPAN];
        evaluate(job.fixed,0,0,w,h,SPAN,a,s,n,params,f);
        // At most 256 KiB for horizontal patterns, regardless of atlas size.
        // A single horizontal span can simply stay in its scratch vector.
        float[][] columns=w>SPAN && job.cache.length>0 && (long)w*job.cache.length<=65536
                ?new float[job.cache.length][w]:null;
        float[][] rows = wn && depth >= 0 ? new float[3][w] : null;
        int rough = ports[Output.ROUGHNESS.ordinal()], ref = ports[Output.REFLECTANCE.ordinal()];
        int pores = ports[Output.POROSITY.ordinal()], scatter = ports[Output.SUBSURFACE.ordinal()];
        int emission = ports[Output.EMISSION.ordinal()], ao = ports[Output.OCCLUSION.ordinal()];
        int height = ports[Output.HEIGHT.ordinal()], nx = ports[Output.NORMAL_X.ordinal()], ny = ports[Output.NORMAL_Y.ordinal()];
        for (int y=0; y<h; y++) {
            evaluate(job.row,0,y,w,h,1,a,s,n,params,f);
            for(int j:job.broadcast) Arrays.fill(f[j],0,Math.min(w,SPAN),f[j][0]);
            for (int x=0; x<w; x+=SPAN) {
                int start = base + y*stride + x, count = Math.min(SPAN,w-x);
                if(job.a) albedo.get(start,a,0,count);
                if(job.s) specular.get(start,s,0,count);
                if(job.n) normals.get(start,n,0,count);
                if(y==0 || (w>SPAN && columns==null))
                    evaluate(job.column,x,y,w,h,count,a,s,n,params,f);
                if(columns!=null) for(int k=0;k<columns.length;k++) {
                    float[] field=f[job.cache[k]];
                    if(y==0) System.arraycopy(field,0,columns[k],x,count);
                    else System.arraycopy(columns[k],x,field,0,count);
                }
                evaluate(job.pixel,x,y,w,h,count,a,s,n,params,f);
                for (int i=0; i<count; i++) {
                    if (ws) {
                        int v = s[i];
                        if (rough >= 0) v = (v&~255) | byteValue(1-f[rough][i]);
                        if (ref >= 0) v = (v&~0xff00) | Math.min(229,byteValue(f[ref][i]))<<8;
                        if (conductor >= 0) v = (v&~0xff00) | conductor<<8;
                        if (pores >= 0) v = (v&~0xff0000) | Math.round(64*unit(f[pores][i]))<<16;
                        if (scatter >= 0) v = (v&~0xff0000) | (65+Math.round(190*unit(f[scatter][i])))<<16;
                        if (emission >= 0) v = (v&0xffffff) | Math.round(254*unit(f[emission][i]))<<24;
                        s[i] = v;
                    }
                    if (wn) {
                        int v = n[i];
                        if (ao >= 0) v = (v&~0xff0000) | byteValue(f[ao][i])<<16;
                        if (height >= 0) v = (v&0xffffff) | byteValue(f[height][i])<<24;
                        if (nx >= 0) {
                            float u = unit(.5f+.5f*f[nx][i])*2-1, t = unit(.5f+.5f*f[ny][i])*2-1;
                            float inv = 1f/(float)Math.sqrt(Math.max(1, u*u+t*t));
                            v = (v&0xffff0000) | normalByte(u*inv) | normalByte(t*inv)<<8;
                        }
                        if (rows != null) rows[y%3][x+i] = unit(f[height][i])*unit(f[depth][i]);
                        n[i] = v;
                    }
                }
                if (ws) specular.put(start,s,0,count);
                if (wn) normals.put(start,n,0,count);
            }
            if (rows != null && y>0) slope(y-1,w,h,base,stride,albedo,normals,rows);
        }
        if (rows != null) slope(h-1,w,h,base,stride,albedo,normals,rows);
    }

    // Differentiate the float field before 8-bit quantization. UV-space distances give
    // the same slope on a 128 or 1024 sprite. At holes and sprite borders use one-sided differences.
    private static void slope(int y,int w,int h,int base,int stride,IntBuffer a,IntBuffer n,float[][] rows) {
        for (int x=0; x<w; x++) {
            int i = base + y*stride + x;
            int l = x>0 && (a.get(i-1)>>>24)>=96 ? x-1 : x;
            int r = x+1<w && (a.get(i+1)>>>24)>=96 ? x+1 : x;
            int u = y>0 && (a.get(i-stride)>>>24)>=96 ? y-1 : y;
            int d = y+1<h && (a.get(i+stride)>>>24)>=96 ? y+1 : y;
            float gx = (rows[y%3][l]-rows[y%3][r])*w/Math.max(1,r-l);
            float gy = (rows[u%3][x]-rows[d%3][x])*h/Math.max(1,d-u);
            float inv = 1f/(float)Math.sqrt(1+gx*gx+gy*gy);
            n.put(i,(n.get(i)&0xffff0000)|normalByte(gx*inv)|normalByte(gy*inv)<<8);
        }
    }
}
