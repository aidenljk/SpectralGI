import dev.spectralgi.api.MaterialTexture;
import dev.spectralgi.api.Environment;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;

/**
 * A material instance on the eight repeats of one tea bowl. Bake once,
 * reuse it in the scene and write the same packed pixels to a standalone pack.
 * Compile with Studio.java, Celadon and Lantern Pool. See the adjacent README.
 */
public final class GlazeStudy {
    static final String NAME="blue_terracotta", ID="minecraft:block/"+NAME;
    static final String BLOCK="assets/minecraft/textures/block/"+NAME;
    static final int BASE=Studio.SIDE, INDEX=Studio.Finish.INK.ordinal();

    static MaterialTexture bake(BufferedImage image,float roughness,float relief) {
        int n=image.getWidth();
        if(n!=image.getHeight() || n<32 || n>1024 || (n&(n-1))!=0)
            throw new IllegalArgumentException("Expected a square tile from Kiln.zip");
        int[] a=new int[n*n],p=new int[a.length],b=new int[a.length];
        for(int i=0;i<a.length;i++){
            int c=image.getRGB(i%n,i/n);
            a[i]=MaterialTexture.rgba(c>>16&255,c>>8&255,c&255,255);
        }
        Arrays.fill(p,MaterialTexture.spec(Studio.Finish.INK.rough,Studio.Finish.INK.f0,0,0));
        Arrays.fill(b,0xffff8080);
        var tile=new MaterialTexture(ID,n,n,false,false,a,p,b);
        var ink=Studio.kiln.materialGraph(ID).orElseThrow();
        ink.with("roughness",roughness).with("relief",relief).bake(tile);
        return tile;
    }

    // Preserve each existing tile at 128 px, including the cyan vase.
    // Below them, a complete row holds the new blue tile exactly once.
    static ByteBuffer plane(ByteBuffer src,int[] pixels,int w,int top,int n){
        var dst=Studio.bytes(w*(top+n)*4);
        int columns=w/BASE;
        for(int i=0;i<Studio.swatches.length;i++)for(int y=0;y<BASE;y++){
            int a=y*Studio.swatches.length*BASE+i*BASE;
            int b=((i/columns)*BASE+y)*w+(i%columns)*BASE;
            dst.put(b*4,src,a*4,BASE*4);
        }
        for(int y=0;y<n;y++)
            dst.asIntBuffer().put((top+y)*w,pixels,y*n,n);
        return dst;
    }

    static int arrange(Studio studio,MaterialTexture tile){
        var s=studio.s;
        int n=tile.width(),w=Math.max(n,4*BASE),columns=w/BASE;
        int top=(Studio.swatches.length+columns-1)/columns*BASE;
        s.atlas=plane(s.atlas,tile.albedo(),w,top,n);
        s.spec=plane(s.spec,tile.specular(),w,top,n);
        s.normal=plane(s.normal,tile.normal(),w,top,n);
        s.atlasW=s.pbrW=w;
        s.atlasH=s.pbrH=s.atlasUvRows=top+n;
        var q=studio.quads;
        int faces=0;
        for(int p=0;p<q.position();p+=100){
            int id=(int)(q.getFloat(p+12)*Studio.swatches.length);
            if(id==INDEX)faces++;
            for(int k=p;k<p+96;k+=24){
                double u=q.getFloat(k+12)*(double)Studio.swatches.length-id;
                double v=q.getFloat(k+16);
                double x=(id%columns+u)*BASE,y=(id/columns+v)*BASE;
                if(id==INDEX){
                    // Reapply the half-texel margin at the new resolution.
                    x=.5+(u*BASE-.5)*(n-1)/(BASE-1);
                    y=top+.5+(v*BASE-.5)*(n-1)/(BASE-1);
                }
                q.putFloat(k+12,(float)(x/w));
                q.putFloat(k+16,(float)(y/(top+n)));
            }
        }
        return faces;
    }

    static void add(ZipOutputStream zip,String name,byte[] data) throws IOException {
        var e=new ZipEntry(name);
        e.setTimeLocal(java.time.LocalDateTime.of(2020,1,1,0,0));
        zip.putNextEntry(e);
        zip.write(data);
        zip.closeEntry();
    }
    static byte[] png(int[] pixels,int side) throws IOException {
        var im=new BufferedImage(side,side,BufferedImage.TYPE_INT_ARGB);
        for(int i=0;i<pixels.length;i++){
            int c=pixels[i];
            im.setRGB(i%side,i/side,(c&0xff00ff00)|((c&255)<<16)|((c>>16)&255));
        }
        var out=new ByteArrayOutputStream();
        if(!ImageIO.write(im,"png",out))throw new IOException("No PNG writer");
        return out.toByteArray();
    }

    public static void main(String[] args) throws IOException {
        if(args.length!=4)throw new IllegalArgumentException("Kiln.zip newDirectory roughness relief");
        float rough=Float.parseFloat(args[2]),depth=Float.parseFloat(args[3]);
        if(!(rough>=.08f && rough<=.65f && depth>=0 && depth<=.08f))
            throw new IllegalArgumentException("Roughness 0.08 to 0.65, relief 0 to 0.08");
        MaterialTexture tile;
        var studio=new Studio();
        byte[] blue;
        try(var z=new ZipFile(args[0])){
            studio.textures(z);
            var entry=Objects.requireNonNull(z.getEntry(BLOCK+".png"),"Missing blue terracotta");
            try(var in=z.getInputStream(entry)){blue=in.readAllBytes();}
            tile=bake(ImageIO.read(new java.io.ByteArrayInputStream(blue)),rough,depth);
        }
        studio.tea();
        // Two strips of rice paper return grazing sunlight to the dark blue
        // band. The tilted wall of the bowl reflects the table in front of it.
        studio.box(Studio.Finish.RICE,.236,.008,.988,.102,.001,.78);
        studio.box(Studio.Finish.RICE,.318,.008,.988,.019,.001,.78);
        studio.sun(new Studio.Point(.602,.381,1.346),new Studio.Point(.225,.184,.286),
                25.25,new Studio.Point(-.44,.57,.76),false);
        studio.s.exposure=.82f;
        studio.s.camera=Environment.from(studio.s.camera).exposure(0,studio.s.exposure).snapshot();
        int faces=arrange(studio,tile);
        if(faces!=96)throw new IllegalStateException("Expected the tea bowl band");
        studio.sections();
        Path out=Files.createDirectory(Path.of(args[1]));
        studio.s.save(out.resolve("bowl.sgscene"));
        String label="Blue glaze | roughness "+rough+" | relief "+depth;
        try(var zip=new ZipOutputStream(Files.newOutputStream(out.resolve("Glaze.zip"),StandardOpenOption.CREATE_NEW))){
            String meta="{\"pack\":{\"pack_format\":34,\"description\":\""+label+"\"}}";
            add(zip,"pack.mcmeta",meta.getBytes(StandardCharsets.UTF_8));
            add(zip,BLOCK+".png",blue);
            add(zip,BLOCK+"_s.png",png(tile.specular(),tile.width()));
            add(zip,BLOCK+"_n.png",png(tile.normal(),tile.width()));
        }
        System.out.println(label+" | "+tile.width()+" px on "+faces+" quads");
    }
}
