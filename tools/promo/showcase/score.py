"""Original stereo score for the two 24 fps cuts. All voices generated locally, no samples."""
import wave
import numpy as np

SR = 48000

def score(path, duration, tech):
    rng = np.random.default_rng(301 if tech else 211)
    n = int(duration * SR)
    mix = np.zeros((n, 2), np.float32)
    beat = 2/3
    def add(t, a, pan=.5):
        i = int(round(t * SR))
        if not 0 <= i < n: return
        z = a[:n-i]
        mix[i:i+len(z),0] += z * np.sqrt(1-pan)
        mix[i:i+len(z),1] += z * np.sqrt(pan)
    def note(start, pitch, amp, dur, mode, pan):
        f = 440*2**((pitch-69)/12)
        t = np.arange(int(SR*dur), dtype=np.float32)/SR
        q = 2*np.pi*t*f
        if mode == 'key':
            body = (np.sin(q)+.43*np.sin(q*1.0017)+.38*np.sin(q*2.001)*np.exp(-1.2*t)
                    +.17*np.sin(3.004*q)*np.exp(-2.4*t)+.05*np.sin(6.015*q)*np.exp(-7*t))
            sig = body * (1-np.exp(-130*t)) * np.exp(-(1.4+f/1200)*t)
        elif mode == 'bow':
            sig = (np.sin(q+.6*np.sin(t*3))+.55*np.sin(.997*q)+.24*np.sin(2.001*q)
                   +.11*np.sin(3.004*q)) * np.sin(np.pi*t/dur)**2
        else:
            sig = (np.sin(q)+.11*np.sin(2*q))*(1-np.exp(-15*t))*np.exp(-.85*t)
        add(start,sig*amp*np.minimum(1,(dur-t)*12),pan)
    def air(start,dur,level):
        for pan in (.13,.87):
            t=np.arange(int(SR*dur))/SR
            noise=rng.standard_normal(len(t))
            z=np.cumsum(noise)
            z=(z-np.roll(z,42))/6.5-(z-np.roll(z,650))/100
            add(start,level*z*np.sin(np.pi*t/dur)**2,pan)
    chords = [(38,57,62,64,69),(34,53,57,62,65),(41,57,60,65,67),(36,55,60,64,67),
              (31,50,57,58,65),(34,53,60,62,69),(38,52,57,62,65),(36,55,60,62,67),
              (34,53,57,62,69),(41,53,60,65,69),(36,55,60,64,67),(38,57,62,64,69)]
    if tech: chords=chords[2:]+chords[:2]
    for bar in range(int(duration/beat/4)+1):
        ch=chords[bar%len(chords)]
        st=bar*4*beat
        for j,p in enumerate(ch[1:]):
            note(max(0,st-.65)+j*.031,p,.034 if tech else .045,4.35,'bow',[.2,.7,.36,.84][j])
        note(st,ch[0],.123,3.8,'bass',.5)
        pattern=[(0,1),(1.5,3),(2,4),(3.5,2)] if tech else [(0,4),(1.5,3),(2.5,1)]
        if not tech and bar in (2,5,6,7,9):
            pattern=[(0,1),(.5,2),(1,3),(1.5,4),(2.5,3),(3,2),(3.5,3)]
        if not tech and bar==11: pattern=[(0,1),(.12,3),(.24,4),(.32,3)]
        for k,(delay,j) in enumerate(pattern):
            note(st+beat*delay,ch[j]+(12 if (k==1 and bar%3==1) else 0),.08 if k else .146,3,'key',.32+.11*j)
        if bar>0 and st<duration-3:
            t=np.arange(int(SR*.42))/SR
            for b in [0,2]:
                add(st+b*beat,.094*np.sin(2*np.pi*(49*t+1.33*(1-np.exp(-41*t))))*np.exp(-13*t))
            air(st+beat*.86,.19,.009)
            air(st+beat*2.93,.26,.007)
    for i in ([0,8,16,24,32,40] if tech else [0,4.667,8.667,15.33,19.33,22,24.67,28.67]):
        air(max(0,i-1.45),2.45,.019 if not tech else .009)
    for delay,decay in [(.037,.11),(.081,.085),(.139,.09),(.257,.095),(.50,.133),(.75,.108),(1,.084)]:
        a=int(delay*SR)
        mix[a:] += mix[:-a,::-1]*decay
    mix *= (np.minimum(1,np.arange(n)/(.13*SR))*np.minimum(1,np.arange(n)[::-1]/(1.65*SR)))[:,None]
    mix = np.tanh(mix * (.145/max(.005,mix.std())))
    mix *= .87/np.max(np.abs(mix))
    with wave.open(str(path),'wb') as f:
        f.setparams((2,2,SR,0,'NONE',''))
        f.writeframes((mix * 32767).astype('<i2').tobytes())