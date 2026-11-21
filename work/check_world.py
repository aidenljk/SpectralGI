from pathlib import Path
import gzip,io,struct,zipfile,json
from html.parser import HTMLParser

root=Path(__file__).resolve().parents[1]/"outputs"
p=root/"Spectral-1.21.1/.minecraft/saves/Spectral Atrium/level.dat"
b=io.BytesIO(gzip.decompress(p.read_bytes()))
def number(fmt):
    return struct.unpack(">"+fmt,b.read(struct.calcsize(">"+fmt)))[0]
def string():
    return b.read(number("H")).decode("utf8","replace")
def value(tag):
    if tag in (1,2,3,4,5,6): return number(("b","h","i","q","f","d")[tag-1])
    if tag==7: return b.read(number("i"))
    if tag==8: return string()
    if tag==9:
        elem=number("B"); return [value(elem) for _ in range(number("i"))]
    if tag==10:
        d={}
        while (t:=number("B")):
            key=string(); d[key]=value(t)
        return d
    if tag in (11,12): return [number("i" if tag==11 else "q") for _ in range(number("i"))]
    raise ValueError(tag)
assert number("B")==10
string()
level=value(10)["Data"]
print("Saved world",level["LevelName"],"player",level["Player"]["Pos"],"rotation",level["Player"]["Rotation"])
assert abs(level["Player"]["Pos"][0]-12.5)<.01 and abs(level["Player"]["Pos"][2]-18.5)<.01
assert abs(level["Player"]["Rotation"][0]-147)<.1
class Links(HTMLParser):
    def handle_starttag(self,tag,attrs):
        for k,url in attrs:
            if k in ("src","href") and url and not url.startswith(("http:","https:","#")):
                assert (root/"verification"/url).is_file(),url
Links().feed((root/"verification/index.html").read_text("utf8"))
with zipfile.ZipFile(root/"SpectralGI-Prism-1.21.1.zip") as z:
    assert z.read(".minecraft/saves/Spectral Atrium/level.dat")==p.read_bytes()
print("All static report links and packaged world match.")
