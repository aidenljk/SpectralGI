package dev.spectralgi;

import java.util.Arrays;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Resolve disagreements between a 128 px cutout and its promoted mask.
 * The composite already has the true first-hit depth. Use it only at
 * resident terrain owned by an uploaded cutout. Keep the normal depth
 * test for all other pixels, especially pending terrain.
 */
final class DetailDepth {
    private static final boolean ENABLED = Settings.flag("detailDepth",true);

    static final String GLSL = """
            uniform sampler2D rasterDepth;
            uniform usampler2D detailBlocks;
            uniform vec3 detailEye;
            bool promoted(float front) {
                vec4 q = invViewProj * vec4(uv * 2.0 - 1.0, front * 2.0 - 1.0, 1.0);
                if (!(q.w > 0.0)) return false;
                vec3 p = detailEye + q.xyz / q.w;
                if (any(lessThan(p,vec3(0))) || any(greaterThanEqual(p,vec3(48)))) return false;
                ivec3 block = ivec3(p), section = block >> 4;
                int row = section.x + 3 * section.y + 9 * section.z;
                ivec3 local = block & ivec3(15);
                int cell = local.x + 16 * local.y + 256 * local.z;
                uint bits = texelFetch(detailBlocks,ivec2(cell >> 5,row),0).r;
                return (bits & (1u << uint(cell & 31))) != 0u;
            }
            """;

    // Immutable masks in section order, re-uploaded only on a mesh change
    // or crossing a section boundary. All 27 masks fit into 13.5 KiB.
    private final int[][] previous = new int[27][], visible = new int[27][];
    private int texture, depth, eye;
    private float x,y,z;

    void initialize(int program) {
        glUniform1i(glGetUniformLocation(program,"rasterDepth"),3);
        glUniform1i(glGetUniformLocation(program,"detailBlocks"),4);
        eye=glGetUniformLocation(program,"detailEye");
    }

    boolean prepare(MinecraftClient client,Camera camera) {
        var atlas=DetailAtlas.live;
        if(!ENABLED || atlas==null || !atlas.hasCutouts()) return false;
        var caps=GL.getCapabilities();
        if(!(caps.OpenGL45 || caps.GL_ARB_texture_barrier)) return false;
        var fb=client.getFramebuffer();
        if(fb.fbo!=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) || fb.getDepthAttachment()<=0 ||
                fb.textureWidth!=fb.viewportWidth || fb.textureHeight!=fb.viewportHeight) return false;
        var p=camera.getPos();
        int sx=(int)Math.floor(p.x/16),sy=(int)Math.floor(p.y/16),sz=(int)Math.floor(p.z/16);
        Scene.detailMasks(sx,sy,sz,visible);
        for(var layer:visible) if(layer!=null) {
            depth=fb.getDepthAttachment();
            x=(float)(p.x-16.0*(sx-1));
            y=(float)(p.y-16.0*(sy-1));
            z=(float)(p.z-16.0*(sz-1));
            return true;
        }
        return false;
    }

    void bind() {
        glActiveTexture(GL_TEXTURE3);
        glBindTexture(GL_TEXTURE_2D,depth);
        glActiveTexture(GL_TEXTURE4);
        boolean allocate=texture==0;
        if(allocate) texture=glGenTextures();
        glBindTexture(GL_TEXTURE_2D,texture);
        if(allocate) {
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D,0,GL_R32UI,DetailMask.WORDS,visible.length,0,
                    GL_RED_INTEGER,GL_UNSIGNED_INT,0L);
        }
        if(allocate || !Arrays.equals(previous,visible)) {
            try(var stack=MemoryStack.stackPush()) {
                var words=stack.callocInt(DetailMask.WORDS*visible.length);
                for(int i=0;i<visible.length;i++) if(visible[i]!=null)
                    words.put(i*DetailMask.WORDS,visible[i]);
                glTexSubImage2D(GL_TEXTURE_2D,0,0,0,DetailMask.WORDS,visible.length,
                        GL_RED_INTEGER,GL_UNSIGNED_INT,words);
            }
            System.arraycopy(visible,0,previous,0,visible.length);
        }
        glActiveTexture(GL_TEXTURE0);
        glUniform3f(eye,x,y,z);
        // ARB_texture_barrier: one non-overlapping full-screen triangle,
        // exactly one depth fetch at this fragment's own pixel, no filtering.
        GL45C.glTextureBarrier();
    }

    void finish() { GL45C.glTextureBarrier(); }

    void close() {
        if(texture!=0) glDeleteTextures(texture);
        texture=0;
        Arrays.fill(previous,null);
        Arrays.fill(visible,null);
    }
}
