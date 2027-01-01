"""Copperleaf. Original procedural LabPBR test assets and a cutout canopy.
Build a resource pack for Java Edition 1.21.1. No game files are needed.
"""
import argparse, io, json, zipfile
from pathlib import Path
import numpy as np
from PIL import Image

def channels(h, strength, ao):
    # Tangent-space slope of a periodic height field. DirectX green points down.
    dh, dw = np.gradient(h)
    n = np.stack([-dw*strength, -dh*strength, np.ones_like(h)], -1)
    n /= np.linalg.norm(n,axis=-1,keepdims=True)
    return np.stack([128+127*n[...,0],128+127*n[...,1],ao,255*h],-1)

def textures(size):
    y,x = (np.indices((size,size),np.float32)+.5)/size
    pi = np.pi
    ones=np.ones_like(x)
    def rgba(*args):
        return np.stack([k*ones for k in args],-1)
    # Two sprays on each card. The silhouettes and the bright ribs are
    # independent of the number of pixels used to rasterise the pattern.
    coverage=np.zeros_like(x)
    z=np.zeros_like(x)
    shade=np.zeros_like(x)
    for side in (-1,1):
        for j in range(5):
            u=(x-.5)*side
            v=.94-y-.157*j
            t=(u+.57*v)/.405
            s=(v-.57*u)/.106
            f=1-(2*t-1)**2-s*s
            inside=f>0
            coverage[inside]=1
            ribs=.12*np.cos(2*pi*6*(t-.23*np.abs(s)))
            height=.22+.58*np.sqrt(np.maximum(f,0))+.13*np.exp(-s*s*180)+ribs*.29
            z=np.where(inside,height,z)
            shade=np.where(inside,.4+.26*t+.17*(1-abs(s))+.075*side+ribs,shade)
    stem=(abs(x-.50)<.011)&(y>.12)
    z[stem]=.7
    shade[stem]=.79
    coverage[stem]=1
    yield 'oak_leaves', rgba(87+163*shade,114+132*shade,43+112*shade,255*coverage), rgba(99+75*shade,10,146,255), channels(z,size*.072,ones*255)
    # Rounded flutes and a fine repeating strand. Uniform specular plates
    # exercise exact page sharing without requiring lossy texture compression.
    for j,(name,base,metal) in enumerate([('copper_block',(190,91,52),234),('oxidized_copper',(40,144,136),10),
              ('quartz_block_side',(238,217,183),11),('polished_deepslate',(49,63,78),9),
              ('gold_block',(255,179,56),231),('iron_block',(152,170,180),230),
              ('bricks',(154,80,57),9),('stone',(113,105,102),10)]):
        angle=np.arctan2(y-.5,x-.5)
        radius=np.hypot(x-.5,y-.5)
        wave=.5+.5*np.cos(2*pi*(x*(4+j%3)+.28*np.sin(2*pi*y)))
        rim=np.clip(np.minimum(np.minimum(x,1-x),np.minimum(y,1-y))*27,0,1)
        motif=np.exp(-((radius-.293-.03*np.cos(8*angle))/.019)**2)
        h=.22+rim*(.24+.15*wave+.31*motif)
        value=(.55+.45*rim)*(.84+.12*wave+.095*motif+.03*np.sin(2*pi*(57*y+3*x)))
        yield name, rgba(*(v*value for v in base),255),rgba(182 if metal>229 else 126,metal,18,255),channels(h,size*.096,ones*255)

def leaf_model():
    # Separate rotated panels, with no second copy of a coincident face.
    # A very thin box gives both sides a physically distinct intersection.
    def panel(angle,axis,depth):
        return {"from":[0,0,depth-.055],"to":[16,16,depth+.055],
                "rotation":{"origin":[8,8,8],"axis":axis,"angle":angle,"rescale":False},
                "faces":{k:{"uv":[0,0,16,16],"texture":"#leaf","tintindex":0} for k in ["north","south"]}}
    return {"ambientocclusion":False,"textures":{"particle":"#leaf","leaf":"minecraft:block/oak_leaves"},
            "elements":[panel(45,'y',8),panel(-45,'y',8),panel(22.5,'x',4.6),panel(-22.5,'x',11.4)]}

# The mixed pack deliberately occupies 31 of 32 quarter-resolution tiles
# in the seven-material test view, plus a referenced 128 px suffix sprite.
SIZES = {'copper_block':512, 'oxidized_copper':512, 'polished_deepslate':512,
         'gold_block':256, 'iron_block':256, 'stone':256}


def export(size,count,dst,mixed,metadata=False,frame_size=256):
    n=0
    def write(pack,key,*maps):
        nonlocal n
        ns,tex=key.split(':')
        for suffix,a in zip(['','_s','_n'],maps,strict=True):
            b=io.BytesIO()
            Image.fromarray(a if a.dtype==np.uint8 else np.rint(a).clip(0,255).astype('u1')).save(b,format='PNG',compress_level=1)
            file='assets/'+ns+'/textures/'+tex+suffix+'.png'
            pack.writestr(file,b.getvalue())
            if metadata and not suffix:
                # Test declarations for a complete square against the
                # multi-frame diamond grid below. Explicit dimensions must
                # follow a reduced sprite without changing the pack.
                props={'texture':{'blur':False,'clamp':False}}
                side=int(a.shape[0])
                if tex.endswith('/fan'):
                    props['animation']={'width':side,'height':side,'frames':[0]}
                elif tex=='block/copper_block':
                    props['animation']={}
                elif tex=='block/iron_block':
                    props['animation']={'width':side,'frametime':2,
                                        'frames':[{'index':0,'time':5}]}
                meta(file+'.mcmeta',props)
        n+=1
    with zipfile.ZipFile(dst,'x',zipfile.ZIP_DEFLATED,compresslevel=1) as pack:
        def meta(name,obj):pack.writestr(name,json.dumps(obj,indent=2))
        meta("pack.mcmeta",dict(pack=dict(pack_format=34,description=f"Silver Fern / {count} distinct LabPBR surfaces")))
        if metadata:
            # A square 4 x 4 filmstrip must never be mistaken for one static
            # detail sprite. Every frame has a unique, exactly testable RGBA.
            n=frame_size
            image=np.empty((4*n,4*n,4),np.uint8)
            for i in range(16):
                x,y=i%4*n,i//4*n
                image[y:y+n,x:x+n]=[13+i*14,47+i*6,223-i*11,255]
            buffer=io.BytesIO()
            Image.fromarray(image).save(buffer,format='PNG',compress_level=1)
            frame='assets/minecraft/textures/block/diamond_block.png'
            pack.writestr(frame,buffer.getvalue())
            meta(frame+'.mcmeta',{'animation':{'width':n,'height':n,'frametime':7}})
        tex='fern:block/fronds/fan'
        model=leaf_model()
        model['textures']['leaf']=tex
        meta('assets/fern/models/block/canopy.json',model)
        meta('assets/minecraft/models/block/oak_leaves.json',{'parent':'fern:block/canopy'})
        # A valid colour sprite ending in _s with both companions. It is
        # referenced through a model parent, so it must stay in the game atlas.
        meta('assets/fern/models/block/kept.json',{'parent':'minecraft:block/cube_all','textures':{'all':'fern:block/kept_s'}})
        meta('assets/minecraft/models/block/emerald_block.json',{'parent':'fern:block/kept'})
        p=np.zeros((128,128,4),'u1')
        p[:]=[86,153,79,255]
        b=p.copy();b[:]=[239,42,132,255]
        b[::8,:,0]=55;b[:,::8,1]=249
        c=p.copy();c[:]=[128,128,255,255]
        write(pack,'fern:block/kept',p,b,c)
        for side in ([256,512,1024] if mixed else [size]):
            for name,*maps in textures(side):
                if mixed and SIZES.get(name,1024)!=side:
                    continue
                write(pack,tex if name=='oak_leaves' else 'minecraft:block/'+name,*maps)
        # Each surface is genuinely different. The maps emulate high-frequency
        # procedural grain but avoid pathological random white noise.
        y,x=np.indices((size,size),np.int32)
        for i in range(n,count):
            a=np.empty((size,size,4),np.uint8)
            grid=(x*(i+19)+y*(41-i)+((x//7+9)*(y//11+1)*i))>>3
            v=grid%61
            a[:,:,0]=(x//8+57+9*i+v)%220+23
            a[:,:,1]=(y//6+15*i-v//3)%146+41
            a[:,:,2]=(2*x//31+3*y//17+4*i-v)%137+31
            a[:,:,3]=255
            s=np.empty_like(a)
            s[:,:,0]=116+v
            s[:,:,1]=8+((i*3+x//101)%5)
            s[:,:,2]=11+(x//113+y//41+i)%23
            s[:,:,3]=255
            r=np.empty_like(a)
            r[:,:,0]=97+v
            r[:,:,1]=112+(grid//7)%32
            r[:,:,2]=239+(grid//31)%17
            r[:,:,3]=111+(grid%119)
            write(pack,'fern:block/cutstone/flute%02d'%i,a,s,r)
            if i%5==4:print('wrote',n,flush=True)
    print('done',n,dst.stat().st_size)
if __name__=='__main__':
    a=argparse.ArgumentParser(description=__doc__)
    a.add_argument('pack',type=Path)
    a.add_argument('--size',type=int,choices=[128,256,512,1024],default=1024)
    a.add_argument('--mixed',action='store_true',help='Mix all four sizes and use 1024 px for the unused tiles')
    a.add_argument('--count',type=int,default=10,help='Total including unused pressure tiles (at least 10)')
    a.add_argument('--metadata',action='store_true',help='Use filtering and one-frame declarations and add an animated diamond block')
    a.add_argument('--frame-size',type=int,choices=(128,256,512,1024),help='Animated frame width and height in the 4 by 4 sheet')
    opt=a.parse_args()
    if opt.frame_size and not opt.metadata:
        a.error('--frame-size requires --metadata')
    if opt.count<10:
        a.error('count must be at least 10')
    export(1024 if opt.mixed else opt.size,opt.count,opt.pack,opt.mixed,opt.metadata,opt.frame_size or 256)
