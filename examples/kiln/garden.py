"""Build a tiny, original albedo pack plus a throw-away QA shot list. No game files."""
import argparse
import json
import math
from pathlib import Path
import random
import struct
import zipfile
import zlib

PALETTE = {
    'cyan': (95, 173, 166), 'green': (126, 161, 113), 'blue': (26, 59, 83),
    'white': (235, 233, 209), 'yellow': (255, 186, 95), 'orange': (241, 95, 40)
}

def pigment(name, size):
    """An RGB PNG. All the material behaviour comes from the two extensions."""
    def chunk(tag, body):
        return struct.pack('>I', len(body)) + tag + body + struct.pack('>I', zlib.crc32(tag + body))
    def pixel(u, v):
        x, y = u-.5, v-.5
        grain = rng.uniform(-.019, .019)
        edge = max(abs(x), abs(y))
        r = math.hypot(x, y)
        if name in ('yellow', 'orange'):
            glow = min(1., max(0., (.383-r)*40))
            fibre = .88 + .12*glow + grain + .028*math.sin(153*x+math.sin(y*17))
            factor = fibre * (.17 + .83*glow) * (.4 if edge > .446 else 1.)
        else:
            d = .5-edge
            flower = max(0., min(1., (.055+abs(x*y)*1.18-r*r)*66))
            band = max(0., 1.-abs(r-.398)*42)
            gold = max(0., 1.-abs(r-.394)*102,1.-abs(r-.042)*113)
            factor = (.91 + grain + .14*flower + .08*band)*(.5 + .5*min(1., d*31))
            return bytes(round(min(255,(1-gold)*c*factor+g*gold))
                         for c,g in zip(PALETTE[name],(229,176,80)))
        return bytes(max(0, min(255, round(channel*factor))) for channel in PALETTE[name])
    rng = random.Random(name)
    row = lambda y: b'\0' + b''.join(pixel((x+.5)/size, (y+.5)/size) for x in range(size))
    header = struct.pack('>IIBBBBB', size, size, 8, 2, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header)
            + chunk(b'IDAT', zlib.compress(b''.join(map(row,range(size))), 9)) + chunk(b'IEND', b''))

def garden():
    """Place a small pool, tiled screen, window and pergola on an empty platform."""
    out = []
    def take(title, clock, x, y, z, yaw, pitch, settle=5):
        commands.append(f'tp @s {958+x} {150+y} {830+z} {yaw} {pitch}')
        out.append(f"{title}|{clock}|{';'.join(commands)}|{settle}")
        commands.clear()
    def block(name, x, y, z, sx=1, sy=1, sz=1):
        start = f'{958+x} {150+y} {830+z}'
        end = f'{957+x+sx} {149+y+sy} {829+z+sz}'
        if sx==sy==sz==1:
            commands.append(f'setblock {start} {name}')
        else:
            commands.append(f'fill {start} {end} {name}')
    commands = ['gamerule randomTickSpeed 0']
    take('arrival', 2400, .5, 5, 12, 180, 11)
    block('air', -16,-3,-17,33,18,34)
    block('polished_deepslate', -14,-2,-13,29,3,28)
    block('smooth_quartz', -9,0,-10,19,1,21)
    block('cut_copper', -8,0,-9,17,1,19)
    block('cyan_terracotta', -7,-1,-8,15,1,17)
    block('water', -7,0,-8,15,1,17)
    for side in (-1,1):
        block('stripped_dark_oak_log', 10*side, 1,-11,1,6,23)
        for z in range(-11,13,4):
            block('stripped_cherry_log',9*side,1,z,1,7,1)
            block('dark_oak_planks',6*side if side>0 else -10,7,z,5,1,1)
        block('cherry_leaves[persistent=true]',8*side if side>0 else -11,8,-9,4,2,19)
        block('cherry_leaves[persistent=true]',7*side if side>0 else -8,7,-4,2,2,7)
    block('blue_terracotta',-10,1,-10,21,7,1)
    block('air',-3,2,-10,7,5,1)
    for s in (-1,1):
        for y in (2,6):
            block('blue_terracotta',3*s,y,-10)
        block('waxed_cut_copper',4*s,1,-9,1,7,1)
        for x in (5,6,7,8):
            for y in range(1,8):
                name = ('white','cyan','cyan','blue')[(x+y)%4]
                block(name+'_terracotta',x*s,y,-9)
    block('dark_oak_planks',-11,8,-10,23,1,2)
    block('cherry_log',-3,-2,-15,1,10,1)
    block('cherry_leaves[persistent=true]',-6,6,-17,9,4,5)
    block('cherry_leaves[persistent=true]',-4,5,-16,4,1,4)
    block('cherry_leaves[persistent=true]',-6,3,-14,3,3,1)
    block('cherry_leaves[persistent=true]',-2,4,-14,1,1,2)
    block('cherry_leaves[persistent=true]',2,5,-13,3,2,2)
    block('moss_block',-6,1,-14,12,1,4)
    block('cherry_leaves[persistent=true]',1,2,-14,4,1,2)
    block('cherry_leaves[persistent=true]',3,2,-12,2,2,1)
    block('cherry_leaves[persistent=true]',-5,6,-8,3,3,3)
    block('cherry_leaves[persistent=true]',6,6,-8,2,2,2)
    block('cherry_leaves[persistent=true]',7,5,-8)
    block('dark_oak_planks',-8,1,-8,17,1,2)
    block('dark_oak_planks',-8,1,-6,2,1,15)
    for x,z in [(-4,6),(-4,3),(-3,0),(-2,-3)]:
        block('smooth_quartz_slab',x,1,z,2,1,2)
    block('flower_pot',7,2,-8)
    block('potted_azalea_bush',8,2,-8)
    block('potted_pink_tulip',6,2,-8)
    take('kiln', 2500, 3.5, 1.87,-4.9, -145, 7)
    take('glaze', 2000, 5.12, 1.52,-6.52,-143, 10)
    for x,z,h in [(4,3,2),(1,0,1),(5,-2,3),(-4,-4,2),(-2,-7,3),(3,-7,2),(-7,1,3),(-7,7,2)]:
        block('stripped_dark_oak_log',x,0,z,1,h,1)
        block('orange_terracotta' if x<0 else 'yellow_terracotta',x,h,z)
        block('dark_oak_slab',x,h+1,z)
    for x,z in [(-5,2), (2,6), (4,-4), (0,-5), (-6,-1)]:
        block('lily_pad',x,1,z)
    take('courtyard',12700,.5,.92,8.5,180,4,8)
    take('reeds',13100,2.7,.66,4.45,-134,3,7)
    take('paper',14400,-1.93,1.0,-.85,163,9)
    return '\n'.join(out)+'\n'

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--size', type=int, default=128, choices=[32,64,128,256,512,1024])
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.output/'Kiln.zip','x') as z:
        def add(name, data):
            z.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_DEFLATED)
        add('pack.mcmeta',json.dumps({'pack':{'pack_format':34,'description':'Kiln | fired pigments'}}))
        for name in PALETTE:
            add(f'assets/minecraft/textures/block/{name}_terracotta.png',pigment(name,args.size))
    (args.output/'garden.txt').write_text(garden(), encoding='utf-8')

if __name__ == '__main__':
    main()
