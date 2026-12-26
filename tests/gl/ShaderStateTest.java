package dev.spectralgi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL33C.*;

/** Exercise texture uploads, sampler dispatch and offline films inside a foreign GL state. */
public final class ShaderStateTest {
    private static final int[] STORE = {GL_PACK_ROW_LENGTH, GL_PACK_SKIP_ROWS, GL_PACK_SKIP_PIXELS,
            GL_UNPACK_ROW_LENGTH, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_PIXELS, GL_PACK_SWAP_BYTES,
            GL_UNPACK_SWAP_BYTES, GL_PACK_SKIP_IMAGES, GL_UNPACK_SKIP_IMAGES};

    static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    static void configure() {
        glViewport(1, 2, 11, 13);
        glBindVertexArray(glGenVertexArrays());
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, 1, 1);
        glEnable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        glClearColor(.05f, .2f, .7f, .125f);
        for (int i = 0; i < 8; i++) {
            glColorMaski(i, (i & 1) != 0, (i & 2) != 0, (i & 4) != 0, true);
            if ((i & 1) == 0) glEnablei(GL_BLEND, i);
        }
        if (GL.getCapabilities().OpenGL40) {
            GL40C.glBlendEquationi(1, GL_FUNC_REVERSE_SUBTRACT);
            GL40C.glBlendFunci(1, GL_SRC_ALPHA, GL_ONE);
        } else if (GL.getCapabilities().GL_ARB_draw_buffers_blend) {
            ARBDrawBuffersBlend.glBlendEquationiARB(1, GL_FUNC_REVERSE_SUBTRACT);
            ARBDrawBuffersBlend.glBlendFunciARB(1, GL_SRC_ALPHA, GL_ONE);
        }
        for (int i = 0; i < 16; i++) {
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, glGenTextures());
            glBindSampler(i, glGenSamplers());
        }
        glActiveTexture(GL_TEXTURE5);
        for (int target : new int[]{GL_PIXEL_UNPACK_BUFFER, GL_PIXEL_PACK_BUFFER}) {
            glBindBuffer(target, glGenBuffers());
            glBufferData(target, 4096L, GL_DYNAMIC_COPY);
        }
        glPixelStorei(GL_PACK_ALIGNMENT, 8);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
        for (int key : STORE) glPixelStorei(key, 1);
        check(glGetError() == GL_NO_ERROR, "fixture");
    }

    static Map<String,String> inspect() {
        Map<String,String> result = new LinkedHashMap<>();
        int unit = glGetInteger(GL_ACTIVE_TEXTURE);
        result.put("unit", Integer.toString(unit));
        for (int i = 0; i < 16; i++) {
            glActiveTexture(GL_TEXTURE0+i);
            result.put("texture " + i, glGetInteger(GL_TEXTURE_BINDING_2D) + "/" + glGetInteger(GL_SAMPLER_BINDING));
        }
        glActiveTexture(unit);
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(4);
            for (int i = 0; i < 8; i++) {
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, bytes);
                String settings = glIsEnabledi(GL_BLEND, i) + "/" + bytes.getInt(0);
                if (GL.getCapabilities().OpenGL40 || GL.getCapabilities().GL_ARB_draw_buffers_blend) settings += "/" + glGetIntegeri(GL_BLEND_EQUATION_RGB, i)
                        + "/" + glGetIntegeri(GL_BLEND_SRC_RGB, i) + "/" + glGetIntegeri(GL_BLEND_DST_ALPHA, i);
                result.put("color " + i, settings);
            }
        }
        var clear = new float[4];
        glGetFloatv(GL_COLOR_CLEAR_VALUE, clear);
        result.put("clear", Arrays.toString(clear));
        var viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        result.put("viewport", Arrays.toString(viewport));
        for (int key : STORE) result.put("store " + key, Integer.toString(glGetInteger(key)));
        for (int key : new int[]{GL_PIXEL_PACK_BUFFER_BINDING,GL_PIXEL_UNPACK_BUFFER_BINDING,
                GL_PACK_ALIGNMENT,GL_UNPACK_ALIGNMENT,GL_CURRENT_PROGRAM,GL_VERTEX_ARRAY_BINDING,
                GL_DRAW_FRAMEBUFFER_BINDING,GL_READ_FRAMEBUFFER_BINDING,GL_READ_BUFFER,GL_DEPTH_WRITEMASK,
                GL_SCISSOR_TEST,GL_CULL_FACE,GL_DEPTH_TEST})
            result.put("state " + key, Integer.toString(glGetInteger(key)));
        int error = glGetError();
        check(error == GL_NO_ERROR, "GL error 0x" + Integer.toHexString(error));
        return result;
    }

    static void verify(Map<String,String> before) {
        var after = inspect();
        before.forEach((key,value) -> check(value.equals(after.get(key)), key + " changed " + value + " to " + after.get(key)));
    }

    static void pixel(int rgb, int r, int g, int b) {
        check(Math.abs((rgb>>16&255)-r)<=1 && Math.abs((rgb>>8&255)-g)<=1 && Math.abs((rgb&255)-b)<=1,
                String.format("pixel %06x expected %d %d %d",rgb,r,g,b));
    }

    // Compare the game's actual daylight shader with the standalone PNG
    // readback. Include premultiplied edges and bloom with zero coverage.
    static void daylight(Path root, Map<String,String> before, float[] camera) throws Exception {
        int w=2048,h=2;
        Path pack=Files.createDirectories(root.resolve("Daylight/shaders"));
        Files.writeString(pack.resolve("final.fsh"), """
                #version 330 core
                const float daylight = .835;
                out vec4 color;
                """ + LiveDisplay.GRADE + """
                void main() {
                    uint u = uint(gl_FragCoord.x)*2654435769u;
                    vec4 v = vec4(uvec4(u, u>>8, u>>16, u>>24)&255u)/255.;
                    color = vec4(daylightLook(v.rgb, v.a), 1.);
                }
                """);
        int[] result = ShaderPost.processImage(root,new float[3*w*h],w,h,"Daylight",null,camera);
        verify(before);
        check(result != null && result.length == w*h,"daylight shader");
        var display = new LiveDisplay(0,0,.835f,LiveDisplay.Fog.CLEAR);
        for (int x=0;x<w;x++) {
            int expected = display.grade(x*0x9e3779b9);
            pixel(result[x],expected&255,expected>>8&255,expected>>16&255);
        }
        System.out.println("PASS daylight shader and PNG readback on "+w+" RGBA values");
    }

    static void postChains(Map<String,String> before, float[] original, int encoded) throws Exception {
        var root = Files.createTempDirectory(Path.of("."), "chain-");
        daylight(root,before,original);
        final int w = 16, h = 8;
        float[] rgb = new float[3*w*h];
        for (int i = 0; i < rgb.length; i += 3) rgb[i] = 1;
        float[] camera = dev.spectralgi.api.Environment.from(original).moonPhase(5).snapshot();
        Path mip = Files.createDirectories(root.resolve("Mips/shaders"));
        Files.writeString(mip.resolve("composite.fsh"), """
                #version 330 core
                /* DRAWBUFFERS:0 */
                const bool colortex3MipmapEnabled = true;
                uniform sampler2D colortex3;
                uniform int moonPhase;
                uniform mat3 gbufferPreviousModelView;
                uniform mat4 gbufferPreviousProjection, gbufferProjectionInverse;
                layout(location=0) out vec4 color;
                void main() {
                    float r = textureLod(colortex3, vec2(.5), 2.).r;
                    float t = (gbufferPreviousProjection * gbufferProjectionInverse)[1][1] * gbufferPreviousModelView[0][0];
                    color = vec4(.125 * float(moonPhase), r * t, .25, 1.);
                }
                """);
        int[] colors = ShaderPost.processImage(root, rgb, w, h, "Mips", null, camera);
        verify(before);
        check(colors != null && colors.length == w*h, "mip chain");
        for (int color : colors) pixel(color, 159, encoded, 64);
        Arrays.fill(rgb, 0);
        colors = ShaderPost.processImage(root, rgb, w, h, "Mips", null, original);
        verify(before);
        for (int color : colors) pixel(color, 0, 0, 64);

        Path bad = Files.createDirectories(root.resolve("Broken/shaders"));
        Files.writeString(bad.resolve("composite.fsh"), """
                #version 330 core
                /* DRAWBUFFERS:24 */
                #error INTENTIONAL_TEST_OF_FAILED_WRITER
                void main() {}
                """);
        Files.writeString(bad.resolve("final.fsh"), """
                #version 330 core
                uniform sampler2D colortex2, colortex4;
                out vec4 color;
                void main() { color = texture(colortex2, vec2(.5)) + texture(colortex4, vec2(.5)); }
                """);
        check(ShaderPost.processImage(root, rgb, w, h, "Broken", null, camera) == null, "unlinked producer");
        verify(before);

        Path incompatible = Files.createDirectories(root.resolve("WrongType/shaders"));
        Files.writeString(incompatible.resolve("final.fsh"), """
                #version 330 core
                uniform samplerCube colortex0;
                out vec4 color;
                void main() { color = texture(colortex0, vec3(1)); }
                """);
        check(ShaderPost.processImage(root, rgb, w, h, "WrongType", null, camera) == null, "cube sampler");
        verify(before);
    }

    static void run(Path root) throws Exception {
        configure();
        var before = inspect();
        try (var state = new GlState(6,7)) {
            state.premultiplied();
            check(glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING)==0 && glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING)==0,
                    "pixel buffers");
            check(glGetInteger(GL_SAMPLER_BINDING)==0 && glGetInteger(GL_PACK_SKIP_PIXELS)==0,"unpack");
        }
        verify(before);
        final int w=17,h=9;
        float[] rgb=new float[3*w*h],depth=new float[w*h],camera=new float[128];
        camera[5]=-1; camera[6]=1; camera[10]=1; camera[12]=.4f; camera[13]=(float)w/h; camera[15]=1;
        camera[18]=6.25f; camera[25]=.25f; camera[33]=.125f; camera[39]=.75f;
        Arrays.fill(depth,.1f);
        for(int i=0;i<w;i++) {
            depth[i]=.05f;
            depth[(h-1)*w+i]=0;
            rgb[3*i]=1;
            rgb[3*((h-1)*w+i)+2]=1;
        }
        String weather="SGI-Test-Weather";
        int[] first=ShaderPost.processImage(root,rgb,w,h,weather,depth,camera);
        verify(before);
        check(first!=null,"missing weather pass");
        pixel(first[0],64,191,32);
        pixel(first[1],159,0,128);
        pixel(first[2],255,0,0);
        pixel(first[(h-1)*w+2],0,0,0);
        // Unit exposure passes through the display curve before this pack.
        double white = (2.51+.03)/(2.43+.59+.14);
        int encoded=(int)Math.round(255*(1.055*Math.pow(white,1/2.4)-.055));
        pixel(first[3],0,0,encoded);
        pixel(first[(h-1)*w+3],encoded,0,0);
        check(ShaderPost.processImage(root,rgb,w,h,weather,null,camera)==null,"missing depth");
        verify(before);
        try {
            ShaderPost.processImage(root,new float[1],w,h,weather,depth,camera);
            throw new AssertionError("truncated image accepted");
        } catch (IllegalArgumentException expected) { verify(before); }
        for(String name:new String[]{"SGI-Test-Core","SGI-Test-Classic","SGI-Test-PTGI.zip"}) {
            int[] pixels=ShaderPost.processImage(root,rgb,w,h,name,depth,camera);
            verify(before);
            check(pixels!=null && pixels.length==w*h,"pack " + name);
        }
        check(Arrays.equals(first,ShaderPost.processImage(root,rgb,w,h,weather,depth,camera)),"pack reload");
        postChains(before, camera, encoded);
        // A running take keeps the original code and amount through UI reloads and
        // in-place edits. Only its GL task runs here, its PNG runs on the worker.
        var local = Files.createTempDirectory(Path.of("."), "pack-");
        Path source = local.resolve(weather + "/shaders/final.fsh");
        Files.createDirectories(source.getParent());
        Files.copy(root.resolve(weather + "/shaders/final.fsh"), source);
        var submitted = new ArrayBlockingQueue<Runnable>(1);
        var owner = Thread.currentThread();
        Executor client = task -> {
            if (Thread.currentThread() == owner) task.run();
            else submitted.add(task);
        };
        var pinned = OfflineShader.pin(local, weather, true, 1f, client);
        check(pinned.enabled(), "look missing");
        check(OfflineShader.pin(local, weather, true, 1f, client).key().equals(pinned.key()), "unstable look key");
        var faded = OfflineShader.pin(local, weather, true, 0f, client);
        check(!faded.key().equals(pinned.key()), "amount not in key");
        check(!Arrays.equals(faded.filter().render(w,h,rgb,depth,camera),first), "ignored strength");
        check(!OfflineShader.pin(local, weather, false, 1f, client).key().equals(pinned.key()), "full tail not in key");
        String code = Files.readString(source).replace("rainStrength, wetness, thunderStrength", "0.0, 1.0, 0.0");
        Files.writeString(source, code);
        var changed = OfflineShader.pin(local, weather, true, 1f, client);
        check(!changed.key().equals(pinned.key()), "same-name replacement not detected");
        pixel(changed.filter().render(w,h,rgb,depth,camera)[0],0,255,0);
        check(!OfflineShader.pin(local, "missing", true, 1f, client).enabled(), "missing pack enabled");
        ShaderPost.reload();
        ShaderPost.strength = 0f;
        Path png = local.resolve("frame-00001-post.png");
        var job = new FutureTask<Void>(() -> {
            pinned.write(png,w,h,rgb,depth,camera);
            return null;
        });
        Thread.ofPlatform().daemon().start(job);
        Runnable work = submitted.poll(5, TimeUnit.SECONDS);
        check(work != null && !job.isDone() && Files.notExists(png), "published before GL completed");
        work.run();
        job.get(10, TimeUnit.SECONDS);
        var result = javax.imageio.ImageIO.read(png.toFile());
        for (int i=0; i<first.length; i++)
            check((result.getRGB(i%w,i/w) & 0xffffff)==first[i],"pinned film pixel " + i);
        verify(before);
        ShaderPost.reload();
        verify(before);
        System.out.printf("PASS %d state checks per transition, depth, orientation, failures, pinned worker PNG and pack switches%n",
                before.size());
    }

    public static void main(String[] args) throws Exception {
        check(glfwInit(),"GLFW");
        long window=0;
        try {
            glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
            boolean modern = args.length > 1 && args[1].equals("modern");
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, modern ? 4 : 3);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, modern ? 6 : 3);
            glfwWindowHint(GLFW_OPENGL_PROFILE,GLFW_OPENGL_CORE_PROFILE);
            window=glfwCreateWindow(32,32,"SpectralGI shader test",0,0);
            check(window!=0,"hidden context");
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("GL " + glGetString(GL_VERSION) + ", indexed blend " +
                    (GL.getCapabilities().OpenGL40 ? "core" : GL.getCapabilities().GL_ARB_draw_buffers_blend ? "ARB" : "global"));
            run(Path.of(args[0]));
        } finally {
            if(window!=0) glfwDestroyWindow(window);
            glfwTerminate();
        }
    }
}
