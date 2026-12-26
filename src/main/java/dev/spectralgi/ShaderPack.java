package dev.spectralgi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * An OptiFine / Iris shader pack (a folder or a .zip in <game>/shaderpacks) read as a POST-PROCESSING chain for SpectralGI's
 * image. SpectralGI already computes the lighting (path-traced GI, reflections, refraction, shadows), so a pack's gbuffers,
 * shadow and deferred programs never run: only its composite and final programs are candidates, and of those only the tail
 * that works on a finished image (ShaderPost picks it from the samplers each linked program really uses: a pass that reads
 * the pack's own material / normal buffers or shadow maps is lighting and is left out, with everything before it).
 *  - Traditional packs (BSL, Complementary, Sildur's, ...): their bloom, depth of field, lens effects, tonemapping and colour
 *    grading run on our image.
 *  - Path-traced / voxel GI packs (SEUS PTGI, Rethinking Voxels, ...): the same rule blocks their GI / reflection passes (they
 *    read the voxel / shadow data their gbuffer passes would have produced); their post-processing runs on our image.
 * This class needs no OpenGL: it reads files, expands #include, evaluates shaders.properties, and rewrites OptiFine-era GLSL
 * (#version 120 or "compatibility" profiles: gl_FragData, texture2D, varying, ftransform ...) to the core profile Minecraft's
 * context provides.
 */
final class ShaderPack {
    enum Kind { TRADITIONAL, PATH_TRACED }

    /** One composite / final program. drawBuffers: colortex index per fragment output location. */
    static final class Pass {
        final String name; final String vertex, fragment; final int[] drawBuffers; final boolean isFinal;
        final float scale, offsetX, offsetY;
        /** The fragment code that survives the pack's #if logic (our evaluation), comments removed: what the pass does. */
        final String active;
        Pass(String name, String vertex, String fragment, int[] drawBuffers, boolean isFinal, float scale, float offsetX, float offsetY, String active) {
            this.name = name; this.vertex = vertex; this.fragment = fragment; this.drawBuffers = drawBuffers; this.isFinal = isFinal;
            this.scale = scale; this.offsetX = offsetX; this.offsetY = offsetY; this.active = active;
        }
    }

    final String name;
    final Kind kind;
    final List<Pass> passes = new ArrayList<>();
    /** GL internal format name per colortex (RGBA16F ...), from "const int colortexNFormat = X;" declarations. */
    final String[] formats = new String[16];
    final boolean[] persistent = new boolean[16];            // colortexNClear = false: kept across frames (history buffers)
    final boolean[] mipmapped = new boolean[16];
    final float[][] clearColors = new float[16][];
    /** Custom textures for the composite stage: sampler name -> image bytes (PNG). noisetex too. */
    final Map<String, byte[]> customTextures = new HashMap<>();
    final int noiseResolution;
    final List<String> notes = new ArrayList<>();
    private final Map<String, String> defines;                // option macros of the pack (first definition), for program conditions

    private static final String[] ALIASES = {"gcolor", "gdepth", "gnormal", "composite", "gaux1", "gaux2", "gaux3", "gaux4"};

    static Path directory() {
        return net.minecraft.client.MinecraftClient.getInstance().runDirectory.toPath().resolve("shaderpacks");
    }

    /** Packs in <game>/shaderpacks: folders with a shaders/ folder, and zip files. */
    static List<String> available() {
        List<String> out = new ArrayList<>();
        Path dir = directory();
        if (!Files.isDirectory(dir)) return out;
        try (var list = Files.list(dir)) {
            list.sorted().forEach(p -> {
                String n = p.getFileName().toString();
                if (Files.isDirectory(p.resolve("shaders")) || n.toLowerCase(Locale.ROOT).endsWith(".zip")) out.add(n);
            });
        } catch (IOException ignored) {}
        return out;
    }

    /** What will be rendered, independent of directory, zip order and timestamps.
     * Expanded sources can exceed writeUTF's 64 KiB limit. Frame the long fields explicitly. */
    String fingerprint(boolean full, float strength, String selection) throws IOException {
        var digest = SceneSnapshot.digest();
        try (var out = new java.io.DataOutputStream(
                new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest))) {
            out.writeUTF("offline-post-v1");
            out.writeUTF(name);
            out.writeBoolean(full);
            out.writeFloat(strength);
            out.writeUTF(selection);
            out.writeInt(noiseResolution);
            out.writeUTF(java.util.Arrays.toString(formats));
            out.writeUTF(java.util.Arrays.toString(persistent));
            out.writeUTF(java.util.Arrays.toString(mipmapped));
            out.writeUTF(java.util.Arrays.deepToString(clearColors));
            out.writeInt(passes.size());
            for (Pass p : passes) {
                out.writeUTF(p.name);
                out.writeUTF(java.util.Arrays.toString(p.drawBuffers));
                out.writeFloat(p.scale);
                out.writeFloat(p.offsetX);
                out.writeFloat(p.offsetY);
                for (String source : List.of(p.vertex, p.fragment, p.active)) {
                    byte[] code = source.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(code.length);
                    out.write(code);
                }
            }
            for (var entry : new java.util.TreeMap<>(customTextures).entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue().length);
                out.write(entry.getValue());
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    // ---- file access (folder or zip; the zip may hold the pack in a sub-folder)
    private interface Source extends AutoCloseable { byte[] read(String path) throws IOException; @Override void close(); }

    private static Source open(Path pack) throws IOException {
        if (Files.isDirectory(pack)) {
            return new Source() {
                public byte[] read(String path) throws IOException {
                    Path p = pack.resolve(path).normalize();
                    return p.startsWith(pack) && Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
                }
                public void close() {}
            };
        }
        ZipFile zip = new ZipFile(pack.toFile());
        // entry names normalised ('\' written by some zip tools); the pack may sit in one sub-folder of the zip
        Map<String, ZipEntry> entries = new HashMap<>();
        var all = zip.entries();
        while (all.hasMoreElements()) { ZipEntry e = all.nextElement(); entries.put(e.getName().replace('\\', '/'), e); }
        String prefix = "";
        if (entries.keySet().stream().noneMatch(n -> n.startsWith("shaders/"))) {
            for (String n : entries.keySet()) {
                int at = n.indexOf("shaders/");
                if (at > 0 && n.indexOf('/') == at - 1) { prefix = n.substring(0, at); break; }
            }
        }
        final String root = prefix;
        return new Source() {
            public byte[] read(String path) throws IOException {
                ZipEntry entry = entries.get(root + path);
                if (entry == null || entry.isDirectory()) return null;
                try (InputStream in = zip.getInputStream(entry)) { return in.readAllBytes(); }
            }
            public void close() { try { zip.close(); } catch (IOException ignored) {} }
        };
    }

    // ---- loading
    static ShaderPack load(String packName, int dimension) throws IOException {
        return load(directory(), packName, dimension);
    }

    static ShaderPack load(Path root, String packName, int dimension) throws IOException {
        root = root.toAbsolutePath().normalize();
        Path pack = root.resolve(packName).normalize();
        if (!pack.startsWith(root)) throw new IOException("invalid shader pack name");
        try (Source src = open(pack)) { return new ShaderPack(packName, src, dimension); }
    }

    private ShaderPack(String name, Source src, int dimension) throws IOException {
        this.name = name;
        String world = dimension == 0 ? "world0" : dimension == -1 ? "world-1" : "world1";
        Properties props = new Properties();
        byte[] pb = src.read("shaders/shaders.properties");
        if (pb != null) props.load(new java.io.StringReader(joinContinuations(new String(pb, StandardCharsets.UTF_8))));
        // option macros (defaults) from every source the composite / final programs include
        defines = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        names.add("composite");
        for (int i = 1; i <= 99; ++i) names.add("composite" + i);
        names.add("final");
        boolean voxel = false;
        for (String program : names) {
            String fsh = programSource(src, world, program + ".fsh");
            if (fsh == null) continue;
            String vsh = programSource(src, world, program + ".vsh");
            sources.put(program, fsh);
            collectDefines(fsh);
            if (vsh != null) { sources.put(program + "#v", vsh); collectDefines(vsh); }
        }
        for (String probe : new String[]{"shadowcomp.fsh", "shadowcomp.csh", "shadowcomp1.fsh", "setup.csh", "setup1.csh", "begin.csh", "prepare.csh"})
            if (src.read("shaders/" + probe) != null) voxel = true;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("ptgi") || lower.contains("path") || lower.contains("voxel") || lower.contains("rethinking")) voxel = true;
        for (String s : sources.values()) if (s.contains("voxelSampler") || s.contains("VOXEL") && s.contains("PATH_TRAC")) voxel = true;
        kind = voxel ? Kind.PATH_TRACED : Kind.TRADITIONAL;
        // buffer settings from declarations anywhere in the composite / final sources
        for (String s : sources.values()) parseBufferSettings(s);
        noiseResolution = parseInt(constValue(sources.values(), "noiseTextureResolution"), 256);
        // custom textures of the composite stage and the noise texture
        for (String key : props.stringPropertyNames()) {
            String v = props.getProperty(key).trim();
            String sampler = null;
            if (key.startsWith("texture.composite.")) sampler = key.substring("texture.composite.".length());
            else if (key.equals("texture.noise")) sampler = "noisetex";
            if (sampler == null || v.isEmpty() || v.startsWith("minecraft:") || v.contains(" ")) continue;
            String path = v.startsWith("/") ? "shaders" + v : "shaders/" + v;
            byte[] image = src.read(path);
            if (image != null && v.toLowerCase(Locale.ROOT).endsWith(".png")) customTextures.put(sampler, image);
            else notes.add("custom texture " + key + " (" + v + ") not supported");
        }
        // programs, in order, with their enable conditions, draw buffers and viewport scale
        for (String program : names) {
            String fsh = sources.get(program);
            if (fsh == null) continue;
            String condition = props.getProperty("program." + program + ".enabled");
            if (condition == null) condition = props.getProperty("program." + world + "/" + program + ".enabled");
            if (condition != null && !evaluate(condition.trim())) continue;
            boolean isFinal = program.equals("final");
            String live = active(fsh);                      // directives inside #if branches: only the taken ones count
            int[] draw = drawBuffers(live);
            float scale = 1, ox = 0, oy = 0;
            String sc = props.getProperty("scale." + program);
            if (sc != null) {
                String[] f = sc.trim().split("\\s+");
                try {
                    if (f.length != 1 && f.length != 3) throw new NumberFormatException();
                    scale = Float.parseFloat(f[0]);
                    if (f.length == 3) { ox = Float.parseFloat(f[1]); oy = Float.parseFloat(f[2]); }
                    if (!(scale > 0 && scale <= 1) || !Float.isFinite(ox) || !Float.isFinite(oy))
                        throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    scale = 1; ox = oy = 0;
                    notes.add("scale." + program + " not understood");
                }
            }
            String vsh = sources.get(program + "#v");
            passes.add(new Pass(program, transformVertex(vsh == null ? DEFAULT_VERTEX : vsh), transformFragment(fsh, draw.length), draw, isFinal, scale, ox, oy,
                    stripComments(live)));
        }
    }

    private static String joinContinuations(String text) { return text.replace("\\\r\n", " ").replace("\\\n", " "); }

    private static String programSource(Source src, String world, String file) throws IOException {
        String path = "shaders/" + world + "/" + file;
        byte[] b = src.read(path);
        if (b == null) { path = "shaders/" + file; b = src.read(path); }
        return b == null ? null : expand(src, path, new String(b, StandardCharsets.UTF_8), 0);
    }

    private static final Pattern INCLUDE = Pattern.compile("^\\s*#\\s*include\\s+[\"<]([^\">]+)[\">]", Pattern.MULTILINE);

    /** #include expansion: "/x" from the shaders/ root, "x" relative to the including file. */
    private static String expand(Source src, String path, String text, int depth) throws IOException {
        if (depth > 32) throw new IOException("#include nesting too deep at " + path);
        Matcher m = INCLUDE.matcher(text);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(text, last, m.start());
            String inc = m.group(1).replace('\\', '/');
            String target = inc.startsWith("/") ? "shaders" + inc : path.substring(0, path.lastIndexOf('/') + 1) + inc;
            target = normalize(target);
            byte[] b = src.read(target);
            if (b == null) throw new IOException("missing include " + inc + " in " + path);
            out.append(expand(src, target, new String(b, StandardCharsets.UTF_8), depth + 1)).append('\n');
            last = m.end();
        }
        out.append(text.substring(last));
        return out.toString();
    }

    private static String normalize(String path) {
        List<String> parts = new ArrayList<>();
        for (String p : path.split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) { if (!parts.isEmpty()) parts.remove(parts.size() - 1); }
            else parts.add(p);
        }
        return String.join("/", parts);
    }

    // ---- option macros and program conditions
    private static final Pattern DEFINE = Pattern.compile("^\\s*(//\\s*)?#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)(?:[ \\t]+([^\\r\\n/]*))?", Pattern.MULTILINE);

    private void collectDefines(String text) {
        Matcher m = DEFINE.matcher(text);
        while (m.find()) {
            if (m.group(1) != null) continue;                 // commented-out option (OptiFine toggle off by default)
            defines.putIfAbsent(m.group(2), m.group(3) == null ? "1" : m.group(3).trim());
        }
    }

    /** OptiFine program conditions: names (defined, non-zero), !, &&, ||, parentheses, defined(X). */
    boolean evaluate(String expr) {
        return new Object() {
            int at;
            boolean or() { boolean v = and(); while (skip("||")) v |= and(); return v; }
            boolean and() { boolean v = unary(); while (skip("&&")) v &= unary(); return v; }
            boolean unary() {
                if (skip("!")) return !unary();
                if (skip("(")) { boolean v = or(); skip(")"); return v; }
                String id = ident();
                if (id.equals("defined")) { boolean p = skip("("); String n = ident(); if (p) skip(")"); return defines.containsKey(n); }
                if (id.isEmpty()) { ++at; return false; }
                if (id.equals("true")) return true;
                if (id.equals("false")) return false;
                String v = defines.get(id);
                if (v == null) return false;
                try { return Double.parseDouble(v) != 0; } catch (NumberFormatException e) { return true; }
            }
            String ident() {
                ws(); int s = at;
                while (at < expr.length() && (Character.isLetterOrDigit(expr.charAt(at)) || expr.charAt(at) == '_')) ++at;
                return expr.substring(s, at);
            }
            boolean skip(String t) { ws(); if (expr.startsWith(t, at)) { at += t.length(); return true; } return false; }
            void ws() { while (at < expr.length() && Character.isWhitespace(expr.charAt(at))) ++at; }
        }.or();
    }

    // ---- buffer settings
    private static final Pattern FORMAT = Pattern.compile("const\\s+int\\s+(\\w+?)Format\\s*=\\s*(\\w+)\\s*;");
    private static final Pattern CLEAR = Pattern.compile("const\\s+bool\\s+(\\w+?)Clear\\s*=\\s*(true|false)\\s*;");
    private static final Pattern MIPMAP = Pattern.compile("const\\s+bool\\s+(\\w+?)MipmapEnabled\\s*=\\s*(true|false)\\s*;");
    private static final Pattern CLEAR_COLOR = Pattern.compile("const\\s+vec4\\s+(\\w+?)ClearColor\\s*=\\s*vec4\\s*\\(([^)]*)\\)\\s*;");

    private static int bufferIndex(String name) {
        if (name.startsWith("colortex")) { try { int i = Integer.parseInt(name.substring(8)); return i >= 0 && i < 16 ? i : -1; } catch (NumberFormatException e) { return -1; } }
        for (int i = 0; i < ALIASES.length; ++i) if (ALIASES[i].equals(name)) return i;
        return -1;
    }

    private void parseBufferSettings(String s) {
        Matcher m = FORMAT.matcher(s);
        while (m.find()) { int i = bufferIndex(m.group(1)); if (i >= 0) formats[i] = m.group(2); }
        m = CLEAR.matcher(s);
        while (m.find()) { int i = bufferIndex(m.group(1)); if (i >= 0) persistent[i] = m.group(2).equals("false"); }
        m = MIPMAP.matcher(s);
        while (m.find()) { int i = bufferIndex(m.group(1)); if (i >= 0) mipmapped[i] = m.group(2).equals("true"); }
        m = CLEAR_COLOR.matcher(s);
        while (m.find()) {
            int i = bufferIndex(m.group(1));
            if (i < 0) continue;
            String[] f = m.group(2).split(",");
            try {
                float[] c = new float[4];
                for (int k = 0; k < 4; ++k) c[k] = Float.parseFloat(f[Math.min(k, f.length - 1)].trim());
                clearColors[i] = c;
            } catch (NumberFormatException ignored) {}
        }
    }

    private static String constValue(Iterable<String> sources, String name) {
        Pattern p = Pattern.compile("const\\s+\\w+\\s+" + name + "\\s*=\\s*([^;]+);");
        for (String s : sources) { Matcher m = p.matcher(s); if (m.find()) return m.group(1).trim(); }
        return null;
    }

    private static int parseInt(String v, int fallback) {
        if (v == null) return fallback;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return fallback; }
    }

    private static final Pattern DRAWBUFFERS = Pattern.compile("/\\*\\s*DRAWBUFFERS\\s*:\\s*([0-9A-Fa-f]+)\\s*\\*/");
    private static final Pattern RENDERTARGETS = Pattern.compile("/\\*\\s*RENDERTARGETS\\s*:\\s*([0-9,\\s]+)\\*/");

    /** The last DRAWBUFFERS / RENDERTARGETS directive; without one, the gl_FragData indices used (OptiFine's default). */
    private static int[] drawBuffers(String fsh) {
        String value = null;
        int last = -1;
        boolean decimal = false;
        Matcher m = DRAWBUFFERS.matcher(fsh);
        while (m.find()) { value = m.group(1); last = m.start(); }
        m = RENDERTARGETS.matcher(fsh);
        while (m.find()) if (m.start() > last) { value = m.group(1); decimal = true; }

        // A malformed output invalidates this stage only. Bound the allocation even
        // if an untrusted pack declares a gigantic gl_FragData index.
        int n = 1;
        try {
            if (value != null) {
                if (decimal) {
                    String[] fields = value.trim().split(",", 17);
                    if (fields.length > 16) return new int[]{16};
                    int[] targets = new int[fields.length];
                    for (int i = 0; i < targets.length; ++i) targets[i] = Integer.parseInt(fields[i].trim());
                    return targets;
                }
                if (value.length() > 16) return new int[]{16};
                int[] targets = new int[value.length()];
                for (int i = 0; i < targets.length; ++i) targets[i] = Character.digit(value.charAt(i), 16);
                return targets;
            }
            Matcher d = Pattern.compile("gl_FragData\\s*\\[\\s*(\\d+)\\s*\\]").matcher(fsh);
            while (d.find()) {
                int index = Integer.parseInt(d.group(1));
                if (index >= 16) return new int[]{16};
                n = Math.max(n, index + 1);
            }
        } catch (NumberFormatException e) { return new int[]{16}; }
        int[] r = new int[n];
        for (int i = 0; i < n; ++i) r[i] = i;
        return r;
    }

    // ---- GLSL rewriting to the core profile
    static final String DEFAULT_VERTEX = """
            #version 120
            varying vec2 texcoord;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0.xy;
            }
            """;
    private static final Pattern VERSION = Pattern.compile("^\\s*#\\s*version\\s+(\\d+)[^\\n]*$", Pattern.MULTILINE);
    private static final Pattern EXTENSION = Pattern.compile("^(\\s*#\\s*extension\\s+\\w+\\s*:\\s*)require", Pattern.MULTILINE);
    private static final String COMMON = """
            #define SPECTRALGI 1
            #define MC_VERSION 12101
            #define MC_GL_VERSION 330
            #define MC_GLSL_VERSION 330
            #define MC_OS_WINDOWS
            #define MC_RENDER_QUALITY 1.0
            #define MC_SHADOW_QUALITY 1.0
            #define MC_HAND_DEPTH 0.125
            #define texture2D texture
            #define texture3D texture
            #define texture2DLod textureLod
            #define texture3DLod textureLod
            #define texture2DGrad textureGrad
            #define texture2DGradARB textureGrad
            #define texture2DProj textureProj
            #define texelFetch2D texelFetch
            #define texelFetch3D texelFetch
            #define textureSize2D textureSize
            #define shadow2D(s, c) vec4(texture(s, c))
            #define shadow2DLod(s, c, l) vec4(textureLod(s, c, l))
            """;

    private static String header(String source, String stageDefines) {
        Matcher v = VERSION.matcher(source);
        int version = 120;
        String body = source;
        if (v.find()) { version = Integer.parseInt(v.group(1)); body = source.substring(0, v.start()) + source.substring(v.end()); }
        int target = Math.max(330, version);
        body = EXTENSION.matcher(body).replaceAll("$1enable");
        // buffer settings written as real constants would not compile (RGBA16F is no GLSL identifier): OptiFine reads them
        body = FORMAT.matcher(body).replaceAll("").replaceAll("const\\s+int\\s+\\w+Format\\s*=\\s*\\w+\\s*;", "");
        return "#version " + target + " core\n" + COMMON + stageDefines + "#line 1\n" + body;
    }

    private static String transformFragment(String source, int outputs) {
        String s = source;
        boolean legacyOut = Pattern.compile("\\bgl_Frag(Data|Color)\\b").matcher(s).find();
        s = s.replaceAll("\\bgl_FragColor\\b", "sgi_FragData[0]").replaceAll("\\bgl_FragData\\b", "sgi_FragData");
        s = s.replaceAll("\\bvarying\\b", "in");
        s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*(\\d)\\s*\\]", "sgi_TexCoord$1");
        s = s.replaceAll("\\bgl_Color\\b", "sgi_Color");
        s = legacyMatrices(s);
        StringBuilder decl = new StringBuilder();
        if (s.contains("gl_Fog")) {                         // fixed-function fog state (removed from the core profile)
            s = s.replaceAll("\\bgl_Fog\\b", "sgi_Fog");
            decl.append("struct sgi_FogParameters { vec4 color; float density, start, end, scale; };\nuniform sgi_FogParameters sgi_Fog;\n");
        }
        if (legacyOut) {
            int used = 1;
            Matcher d = Pattern.compile("sgi_FragData\\s*\\[\\s*(\\d+)\\s*\\]").matcher(s);
            while (d.find()) used = Math.max(used, Integer.parseInt(d.group(1)) + 1);
            decl.append("out vec4 sgi_FragData[").append(Math.max(used, outputs)).append("];\n");
        }
        for (int i = 0; i < 4; ++i) if (s.contains("sgi_TexCoord" + i)) decl.append("in vec4 sgi_TexCoord").append(i).append(";\n");
        if (s.contains("sgi_Color")) decl.append("in vec4 sgi_Color;\n");
        decl.append(MATRIX_UNIFORMS);
        return header(s, decl.toString());
    }

    private static String transformVertex(String source) {
        String s = source;
        s = s.replaceAll("\\bftransform\\s*\\(\\s*\\)", "(sgi_ortho * sgi_Vertex)");
        s = s.replaceAll("\\bgl_Vertex\\b", "sgi_Vertex");
        s = s.replaceAll("\\bgl_MultiTexCoord\\d\\b", "sgi_Vertex");
        s = s.replaceAll("\\bgl_Normal\\b", "vec3(0.0, 0.0, 1.0)");
        s = s.replaceAll("\\bgl_Color\\b", "vec4(1.0)");
        s = s.replaceAll("\\bgl_FrontColor\\b", "sgi_Color");
        s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*(\\d)\\s*\\]", "sgi_TexCoord$1");
        s = s.replaceAll("\\bgl_ModelViewProjectionMatrix\\b", "sgi_ortho");
        s = legacyMatrices(s);
        s = s.replaceAll("\\battribute\\b", "in").replaceAll("\\bvarying\\b", "out");
        StringBuilder decl = new StringBuilder();
        // a fullscreen triangle; positions and texture coordinates in [0,1] over the screen (OptiFine's quad space)
        decl.append("#define sgi_Vertex vec4(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2), 0.0, 1.0)\n");
        decl.append("const mat4 sgi_ortho = mat4(2.0, 0.0, 0.0, 0.0,  0.0, 2.0, 0.0, 0.0,  0.0, 0.0, -1.0, 0.0,  -1.0, -1.0, 0.0, 1.0);\n");
        for (int i = 0; i < 4; ++i) if (s.contains("sgi_TexCoord" + i)) decl.append("out vec4 sgi_TexCoord").append(i).append(";\n");
        if (s.contains("sgi_Color")) decl.append("out vec4 sgi_Color;\n");
        decl.append(MATRIX_UNIFORMS);
        return header(s, decl.toString());
    }

    /** Fixed-function matrices of the fullscreen pass: identity model-view, the [0,1] orthographic projection. */
    private static final String MATRIX_UNIFORMS = "";
    private static String legacyMatrices(String s) {
        return s.replaceAll("\\bgl_ModelViewMatrixInverse\\b", "mat4(1.0)")
                .replaceAll("\\bgl_ModelViewMatrix\\b", "mat4(1.0)")
                .replaceAll("\\bgl_ProjectionMatrixInverse\\b", "inverse(mat4(2.0,0.0,0.0,0.0, 0.0,2.0,0.0,0.0, 0.0,0.0,-1.0,0.0, -1.0,-1.0,0.0,1.0))")
                .replaceAll("\\bgl_ProjectionMatrix\\b", "mat4(2.0,0.0,0.0,0.0, 0.0,2.0,0.0,0.0, 0.0,0.0,-1.0,0.0, -1.0,-1.0,0.0,1.0)")
                .replaceAll("\\bgl_TextureMatrix\\s*\\[\\s*\\d\\s*\\]", "mat4(1.0)")
                .replaceAll("\\bgl_NormalMatrix\\b", "mat3(1.0)");
    }

    /** Index of a sampler name in colortex space, or -1. */
    static int colortex(String sampler) { return bufferIndex(sampler); }

    // ---- a small GLSL preprocessor: which code of a program is live under the pack's own macros (option defaults, stage
    //      defines in the file). The driver compiles the full source; this only tells us what a pass writes and does.
    private static final Map<String, String> SEED = new HashMap<>(Map.of("MC_VERSION", "12101", "MC_GL_VERSION", "330",
            "MC_GLSL_VERSION", "330", "MC_OS_WINDOWS", "1", "MC_RENDER_QUALITY", "1.0", "MC_SHADOW_QUALITY", "1.0", "MC_HAND_DEPTH", "0.125",
            "SPECTRALGI", "1"));

    static String active(String source) {
        // block comments: code commented out (with its # lines) must not count; buffer directives live in comments, kept
        source = Pattern.compile("(?s)/\\*.*?\\*/").matcher(source).replaceAll(r -> {
            String c = r.group();
            return Matcher.quoteReplacement(c.contains("DRAWBUFFERS") || c.contains("RENDERTARGETS") ? c.replace('\n', ' ') : c.replaceAll("[^\\n]", ""));
        });
        Map<String, String> macros = new HashMap<>(SEED);
        StringBuilder out = new StringBuilder();
        java.util.ArrayDeque<boolean[]> stack = new java.util.ArrayDeque<>();   // {parent active, this branch active, a branch taken}
        boolean live = true;
        for (String line : source.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("#")) { if (live) out.append(line).append('\n'); continue; }
            String d = stripComments(t.substring(1)).trim();
            String word = d.split("[\\s(]", 2)[0], rest = d.substring(word.length()).trim();
            switch (word) {
                case "ifdef", "ifndef", "if" -> {
                    boolean c = word.equals("if") ? number(rest, macros) != 0 : macros.containsKey(rest.split("\\s+")[0]) == word.equals("ifdef");
                    stack.push(new boolean[]{live, live && c, c});
                    live = live && c;
                }
                case "elif" -> {
                    if (stack.isEmpty()) break;
                    boolean[] top = stack.peek();
                    boolean c = !top[2] && number(rest, macros) != 0;
                    top[1] = top[0] && c; top[2] |= c; live = top[1];
                }
                case "else" -> {
                    if (stack.isEmpty()) break;
                    boolean[] top = stack.peek();
                    top[1] = top[0] && !top[2]; top[2] = true; live = top[1];
                }
                case "endif" -> { if (!stack.isEmpty()) live = stack.pop()[0]; }
                case "define" -> {
                    if (!live) break;
                    Matcher m = Pattern.compile("([A-Za-z_]\\w*)(\\([^)]*\\))?\\s*(.*)").matcher(rest);
                    if (m.matches()) macros.put(m.group(1), m.group(2) != null ? "1" : m.group(3).isEmpty() ? "1" : m.group(3).trim());
                }
                case "undef" -> { if (live) macros.remove(rest.split("\\s+")[0]); }
                default -> { if (live) out.append(line).append('\n'); }
            }
        }
        return out.toString();
    }

    static String stripComments(String s) {
        return s.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", "");
    }

    /** #if expressions: integers / floats, macros (expanded, unknown = 0), defined, ! ~ * / % + - << >> < > <= >= == != && ||. */
    private static double number(String expr, Map<String, String> macros) {
        return new Object() {
            int at; final String e = expr;
            double or() { double v = and(); while (op("||")) { double r = and(); v = (v != 0 || r != 0) ? 1 : 0; } return v; }
            double and() { double v = eq(); while (op("&&")) { double r = eq(); v = (v != 0 && r != 0) ? 1 : 0; } return v; }
            double eq() { double v = rel(); while (true) { if (op("==")) v = v == rel() ? 1 : 0; else if (op("!=")) v = v != rel() ? 1 : 0; else return v; } }
            double rel() {
                double v = shift();
                while (true) {
                    if (op("<=")) v = v <= shift() ? 1 : 0; else if (op(">=")) v = v >= shift() ? 1 : 0;
                    else if (peek("<") && !peek("<<")) { ++at; v = v < shift() ? 1 : 0; }
                    else if (peek(">") && !peek(">>")) { ++at; v = v > shift() ? 1 : 0; }
                    else return v;
                }
            }
            double shift() { double v = add(); while (true) { if (op("<<")) v = (long) v << (long) add(); else if (op(">>")) v = (long) v >> (long) add(); else return v; } }
            double add() { double v = mul(); while (true) { if (op("+")) v += mul(); else if (op("-")) v -= mul(); else return v; } }
            double mul() { double v = unary(); while (true) { if (op("*")) v *= unary(); else if (op("/")) { double r = unary(); v = r == 0 ? 0 : v / r; } else if (op("%")) { double r = unary(); v = r == 0 ? 0 : v % r; } else return v; } }
            double unary() {
                if (op("!")) return unary() == 0 ? 1 : 0;
                if (op("-")) return -unary();
                if (op("+")) return unary();
                if (op("~")) return ~(long) unary();
                if (op("(")) { double v = or(); op(")"); return v; }
                ws();
                int s = at;
                if (at < e.length() && (Character.isDigit(e.charAt(at)) || e.charAt(at) == '.')) {
                    while (at < e.length() && (Character.isLetterOrDigit(e.charAt(at)) || e.charAt(at) == '.')) ++at;
                    String n = e.substring(s, at).replaceAll("[fFuUlL]+$", "");
                    try { return n.startsWith("0x") || n.startsWith("0X") ? Long.parseLong(n.substring(2), 16) : Double.parseDouble(n); }
                    catch (NumberFormatException x) { return 0; }
                }
                while (at < e.length() && (Character.isLetterOrDigit(e.charAt(at)) || e.charAt(at) == '_')) ++at;
                String id = e.substring(s, at);
                if (id.isEmpty()) { if (at < e.length()) ++at; return 0; }
                if (id.equals("defined")) { boolean p = op("("); ws(); int s2 = at; while (at < e.length() && (Character.isLetterOrDigit(e.charAt(at)) || e.charAt(at) == '_')) ++at; String n = e.substring(s2, at); if (p) op(")"); return macros.containsKey(n) ? 1 : 0; }
                String v = macros.get(id);
                if (v == null) return 0;
                if (v.equals(id) || v.length() > 200) return 1;
                try { return Double.parseDouble(v.replaceAll("[fFuU]+$", "")); } catch (NumberFormatException x) { }
                Map<String, String> inner = new HashMap<>(macros); inner.remove(id);
                return number(v, inner);
            }
            boolean peek(String t) { ws(); return e.startsWith(t, at); }
            boolean op(String t) { if (peek(t)) { at += t.length(); return true; } return false; }
            void ws() { while (at < e.length() && Character.isWhitespace(e.charAt(at))) ++at; }
        }.or();
    }
}
