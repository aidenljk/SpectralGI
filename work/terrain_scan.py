from pathlib import Path
import zlib
import struct

world=Path(__file__).parent/"forest-game/saves/Spectral Forest/region"
tiles={}
for file in world.glob("r.*.*.mca"):
    a=file.name.split("."); rx,rz=int(a[1]),int(a[2])
    data=file.read_bytes()
    for i in range(1024):
        start=int.from_bytes(data[i*4:i*4+3],"big")*4096
        if not start: continue
        end=start+4+int.from_bytes(data[start:start+4],"big")
        if data[start+4]!=2: continue
        blob=zlib.decompress(data[start+5:end])
        x=32*rx+i%32; z=32*rz+i//32
        tiles[x,z]=int(b"minecraft:oak_log" in blob or b"minecraft:birch_log" in blob)
scores=[]
for (x,z),_ in tiles.items():
    for dx,dz in [(0,-1),(1,0),(0,1),(-1,0)]:
        route=[tiles.get((x+j*dx,z+j*dz),-1) for j in range(16)]
        if min(route)>=0: scores.append((sum(route),x,z,dx,dz))
print("trees",sum(tiles.values()),"scanned",len(tiles),"best",sorted(scores,reverse=True)[:6])
