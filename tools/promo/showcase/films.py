"""Build a 32 s showcase and a 44 s illustrated walkthrough. Run with -h for usage."""
import argparse, math, subprocess
from pathlib import Path
from score import score

# clip, start frame, visible frames, transition width (included in incoming cut)
# Hard cuts between the icy passage and lava and at the surface crossing
# deliberately omit the fast foreground occlusions and the surface discontinuity at 128. Use the repaired ProRes frame at 154.
FILM = [
    ('harbor-glide', 9, 112, 0), ('harbor-village', 65, 96, 14),
    ('cathedral-nave', 7, 160, 16), ('grotto-push', 5, 96, 10),
    ('grotto-push', 177, 64, 0), ('sakura-stream', 7, 64, 10),
    ('sakura-stream', 145, 96, 0)]
TECH = [('cathedral-nave', 0, 192, 0), ('harbor-glide', 0, 192, 0),
        ('grotto-push', 16, 192, 0), ('sakura-stream', 0, 112, 0),
        ('sakura-stream', 158, 80, 0), ('harbor-village', 0, 192, 0)]
GRADES = {
    'harbor-glide':'eq=gamma=1.14:saturation=0.91',
    'harbor-village':'eq=gamma=1.26:saturation=1.06',
    'cathedral-nave':'eq=gamma=1.04:saturation=0.90',
    'grotto-push':'eq=saturation=0.92:gamma=0.98',
    'sakura-stream':'eq=gamma=1.09:saturation=0.83'
}
# 1920 x 1080 design coordinates. Time is always in seconds.
def time(t):
    cs=round(100*t)
    return f'0:{cs//6000:02d}:{cs//100%60:02d}.{cs%100:02d}'
white='F2F4EE'
dim='B9C6CA'
peach='FFB28C'
blue='77E1E0'
def col(c): return c[4:]+c[2:4]+c[:2]
class Titles:
    def __init__(self):
        self.lines=['''[Script Info]
ScriptType: v4.00+
PlayResX: 1920
PlayResY: 1080
ScaledBorderAndShadow: yes
YCbCr Matrix: TV.709
WrapStyle: 2
[V4+ Styles]
Format: Name,Fontname,Fontsize,PrimaryColour,SecondaryColour,OutlineColour,BackColour,Bold,Italic,Underline,StrikeOut,ScaleX,ScaleY,Spacing,Angle,BorderStyle,Outline,Shadow,Alignment,MarginL,MarginR,MarginV,Encoding
Style: A,Segoe UI,40,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text''']
    def event(self,a,b,style,body,z=1):
        self.lines.append(f'Dialogue: {z},{time(a)},{time(b)},A,,0,0,0,,{{{style}}}{body}')
    def text(self,a,b,x,y,size,txt,face='Segoe UI',color=white,space=0,align=7,delay=0,fade=440):
        self.event(a+delay,b,rf'\an{align}\move({x},{y+12},{x},{y},0,660)\fn{face}\fs{size}\fsp{space}\1c&H{col(color)}&\fad({fade},{fade})',txt,3)
    def shape(self,a,b,points,c,fade=0,alpha=0):
        d='m '+' l '.join(f'{round(x)} {round(y)}' for x,y in points)
        self.event(a,b,rf'\pos(0,0)\p1\1c&H{col(c)}&\1a&H{alpha:02X}&\fad({fade},{fade})',d,2)
    def line(self,a,b,x,y,u,v,w,c,fade=0):
        l=max(.1,math.hypot(u-x,v-y)); dx=(v-y)*w/l/2; dy=(x-u)*w/l/2
        self.shape(a,b,[(x+dx,y+dy),(u+dx,v+dy),(u-dx,v-dy),(x-dx,y-dy)],c,fade)
    def dot(self,a,b,x,y,r,c):
        self.shape(a,b,[(x+r*math.cos(i*math.pi/6),y+r*math.sin(i*math.pi/6)) for i in range(12)],c)
    def ray(self,a,b,t,p,q,c,w=3):
        x,y=p; u,v=q; f=max(0,min(1,t))
        self.line(a,b,x,y,x+(u-x)*f,y+(v-y)*f,w,c)
    def signature(self,a,b,y,scale=1):
        for i,c in enumerate(['929BE8','86C9F0','86E4D3','F2DC92','F2AB82','E27C71']):
            x=960+(i-2.5)*20*scale
            self.line(a,b,x-14*scale,y+22*scale,x+14*scale,y-22*scale,6*scale,c,550)
    def end(self,a,b,tech,zh):
        self.signature(a,b-.17,345,1.15)
        self.text(a,b-.17,960,491,142,'SpectralGI','Century Gothic',white,-3,5,.18,600)
        label=('光谱路径追踪  /  Minecraft Java 版' if zh else 'Spectral path tracing for Minecraft Java')
        self.text(a,b-.17,960,615,39,label,'Microsoft YaHei UI' if zh else 'Segoe UI',dim,0,5,.34,510)
        self.text(a,b-.17,960,866,25,'spectralgi.logicneko.com','Consolas',blue,1,5,.46,430)
    def save(self,p):
        p.write_text('\n'.join(self.lines)+'\n',encoding='utf-8-sig')

def film_titles():
    g=Titles()
    g.text(.32,4.44,105,737,25,'S P E C T R A L G I    /    O F F L I N E','Segoe UI Semibold',white,1)
    g.text(.32,4.44,101,777,79,'After dusk','Georgia',white,0,7,.22)
    g.end(28.67,32,False,False)
    return g

def technical(zh):
    g=Titles()
    chapters=[
      ('LIGHT TRANSPORT','光从哪儿来？','Where does light go?',
       '从相机穿过像素追踪一条光线，到达地板后\\N再向墙面反弹，就能估计墙面反射的间接光。',
       'A camera ray hits the floor. Another bounce\\Ncollects light reflected by the walls.'),
      ('SPECTRAL SAMPLING','折射怎样分色？','Why do colours split?',
       '离线渲染一次采样四个波长。穿过色散\\N介质时，不同波长的光会沿不同方向传播。',
       'Offline paths sample four wavelengths.\\NIn dispersive glass, each can refract\\Nat a different angle.'),
      ('ADAPTIVE  /  OFFLINE','把时间花在哪里？','Where is noise costly?',
       '每块 16 × 16 像素分别估计噪声与耗时，\\N据此选择路径追踪或双向估计，再分配采样。',
       'Each 16 × 16 tile tracks variance and cost.\\NIt chooses between path tracing and a\\Nbidirectional estimator, then budgets samples.'),
      ('WATER  /  CAUSTICS','水下的亮点','Speckles under water',
       '穿过水面的阳光很难被随机路径命中。\\N沿水下视线收集附近的散射光子，可以\\N估计这段水体送入镜头的光。',
       'A random path rarely hits the refracted sun.\\NGathering photons near the viewing ray\\Nestimates the light scattered towards us.'),
      ('ADAPTIVE  /  REAL TIME','每帧有多少时间？','How fast is a frame?',
       '游戏中，GPU 耗时持续超出预算时，\\N渲染器会减少反弹次数或降低内部分辨率。\\N负载回落后，再逐步恢复画质。',
       'When GPU time stays over budget, the mod\\Nreduces bounces or internal resolution.\\NQuality returns as the load eases.')]
    for i,(label,cn,en,bodycn,bodyen) in enumerate(chapters):
        a=i*8; b=a+8
        g.text(a,b,92,78,26,'SpectralGI','Century Gothic',white,0)
        g.text(a,b,92,240,23,f'0{i+1}    /    {label}','Consolas',blue,2)
        g.text(a,b,88,296,68 if zh else 65,cn if zh else en,'Microsoft YaHei UI' if zh else 'Georgia',white,0,7,.13)
        g.text(a,b,92,433,32 if zh else 37,bodycn if zh else bodyen,'Microsoft YaHei UI' if zh else 'Segoe UI',dim,0,7,.33)
        g.text(a,b,92,971,21,'示意图   /   离线渲染素材' if zh else 'SCHEMATIC    /    OFFLINE FOOTAGE','Microsoft YaHei UI' if zh else 'Consolas','93A6AA',1)
        for j in range(5): g.line(a,b,650+j*40,987,680+j*40,987,3,peach if i==j else '3E4B54',320)
        for f in range(24,182):
            t=f/24; u=a+t; v=u+1/24; q=(t-1)/6.6
            def line(p,r,c=dim,w=2,advance=1): g.ray(u,v,advance,p,r,c,w)
            def dot(p,c=peach,r=5): g.dot(u,v,*p,r,c)
            if i==0:
                line((100,844),(806,844)); line((806,844),(806,642))
                p=[(142,727),(426,842),(803,747),(580,641)]
                for j in range(3):
                    k=min(1,max(0,q*4.0-j))
                    if k>0:
                        line(p[j],p[j+1],[blue,white,peach][j],3,k)
                        dot(tuple(a1+(a2-a1)*k for a1,a2 in zip(p[j],p[j+1])))
                dot(p[0],blue,8); dot(p[-1],peach,13)
            elif i==1:
                line((345,632),(345,888))
                line((128,854),(345,754),white,4,min(1,q*6))
                for j,c in enumerate(['F99580','F3D383','7BDCC9','9FA4FC']):
                    k=max(0,min(1,(q-.16)*2.4-j*.09))
                    if k: line((345,754),(799,616+j*30),c,4,k)
            elif i==2:
                for y in range(4):
                    for x in range(12):
                        xx=100+x*59; yy=646+y*59
                        hot=(x-7)**2+(y-1)**2<5 or x+y==3
                        c=('DE9F72' if hot else '4F9D9D') if q*16>x else '34404A'
                        g.shape(u,v,[(xx,yy),(xx+52,yy),(xx+52,yy+52),(xx,yy+52)],c)
                        for k in range(4 if hot and q*16>x else 1):
                            dot((xx+16+k%2*19,yy+16+k//2*19),white,3)
            elif i==3:
                line((96,643),(820,643),blue)
                line((114,790),(807,790),white,2)
                length=min(1,q*1.5)*690
                g.shape(u,v,[(114,750),(114+length,750),(114+length,830),(114,830)],blue,0,205)
                for j in range(34):
                    x=125+(j*137)%673; y=667+((j*91 + j*j*37))%220
                    inside=abs(y-790)<40 and x<114+length
                    dot((x,y),peach if inside else '61818A',6 if inside else 4)
                dot((114,790),white,9)
            else:
                line((110,753),(810,753),peach,2)
                for j in range(42):
                    if j>q*51: break
                    x=112+j*16.5; y=784-101*(10<=j<24)+12*math.sin(j*1.93)
                    line((x,866),(x,y),blue if y>=753 else peach,8)
    g.end(40,44,True,zh)
    return g

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument('clips',type=Path)
    ap.add_argument('out',type=Path)
    ap.add_argument('edition', choices=['film','zh','en'])
    ap.add_argument('--width',type=int,default=2560)
    ap.add_argument('--crf',type=int,default=16)
    ap.add_argument('--ffmpeg',default='ffmpeg')
    args=ap.parse_args()
    tech=args.edition!='film'
    dest=args.out.resolve()
    dest.mkdir(exist_ok=True,parents=True)
    name='SpectralGI-'+('Explained-'+args.edition if tech else 'After-Dusk')
    ass=name+'.ass'
    duration=44 if tech else 32
    titles=technical(args.edition=='zh') if tech else film_titles()
    titles.save(dest/ass)
    soundtrack=dest/(name+'.wav')
    score(soundtrack,duration,tech)
    clips=TECH if tech else FILM
    W=args.width; H=W*9//16
    cmd=[args.ffmpeg,'-nostdin','-y','-v','error','-filter_complex_threads','5']
    graph=[]
    total=0
    prev=''
    for i,(shot,start,n,overlap) in enumerate(clips):
        cmd+=['-threads','3','-i',str((args.clips/(shot+'.mov')).resolve())]
        # Never take a frame from the next clip to compensate for a short shot.
        grad=GRADES[shot]
        if shot=='sakura-stream' and start<100: grad+=',colorbalance=rs=0.06:gm=-0.05:bm=0.03'
        if tech:
            layout=f'scale={W}:{H}:flags=lanczos,crop={W//2}:{H},pad={W}:{H}:{W//2}:0:color=0x0D151A'
        else:
            layout=f'scale={W}:{H}:flags=lanczos'
        graph.append(f'[{i}:v]trim=start_frame={start}:end_frame={start+n+overlap},setpts=PTS-STARTPTS,'
                     f'fps=24,settb=1/24,setsar=1,format=yuv444p,{grad},{layout}[s{i}]')
        if i==0: prev='s0'
        else:
            mode=(f'xfade=transition=fade:duration={overlap/24:.6f}:offset={(total-overlap)/24:.6f}'
                  if overlap else 'concat=n=2:v=1:a=0')
            graph.append(f'[{prev}][s{i}]{mode},fps=24,settb=1/24[x{i}]')
            prev=f'x{i}'
        total+=n
    assert total==(960 if tech else 688)
    cmd+=['-i',str(soundtrack)]
    graph.append(f'[{prev}]fade=t=in:s=0:n=13,fade=t=out:s={total-19}:n=19,'
                 f'tpad=stop_mode=add:stop_duration=5:color=black,trim=end_frame={duration*24},'
                 f'ass={ass},setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709,format=yuv420p[out]')
    cmd+=['-filter_complex',';'.join(graph),'-map','[out]','-map',f'{len(clips)}:a:0','-c:v','libx264',
          '-threads','8','-preset','fast','-crf',str(args.crf),'-r','24','-movflags','+faststart',
          '-c:a','aac','-b:a','256k','-af','loudnorm=I=-16:TP=-1.5:LRA=10,aresample=48000',
          '-metadata','title='+('SpectralGI Explained' if tech else 'SpectralGI / After dusk'),name+'.mp4']
    subprocess.run(cmd,cwd=dest,check=True)
if __name__=='__main__': main()
