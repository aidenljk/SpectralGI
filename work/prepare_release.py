from pathlib import Path
import csv
import hashlib
import html
import json
import math
import re
import shutil
import struct
import zipfile

root=Path(__file__).resolve().parents[1]
out=root/"outputs"
project=out/"SpectralGI"
instance=out/"Spectral-1.21.1"
evidence=out/"verification"
raw=root/"work/release2"
scenes=[
    ("overview","展馆全景",7),("water","池边近景",7),("glass","背光染色玻璃",7),
    ("gallery","间接光展厅",7),("underwater","水下",7),("forest","生成森林飞行",7),
    ("water-1080-balanced","1080p 池边 · 均衡档",7),("water-1080-fast","1080p 池边 · 性能档",7),
    ("water-no-caustics","池边 · 关闭焦散",5),("glass-no-dispersion","玻璃 · 关闭色散",3),
    ("gallery-no-gi","展厅 · 关闭 GI",6)]
def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

jar=project/"build/libs/spectralgi-1.0.0.jar"
assert digest(jar)==digest(instance/".minecraft/mods"/jar.name)
with zipfile.ZipFile(jar) as pack:
    for name in ["pathtrace.ptx","spectralgi.dll"]:
        entry="native/windows-x86_64/"+name
        assert pack.read(entry)==(project/"src/main/resources"/entry).read_bytes()
    assert pack.testzip() is None

measurements={}
rows=[]
for folder,name,expected in scenes:
    d=raw/folder
    log=(d/"summary.txt").read_text()
    m=dict(re.findall(r"(\w+)=([^\s]+)",log))
    frames=list(csv.DictReader((d/"frames.csv").open()))
    wall=sorted(float(r["wall_ms"]) for r in frames)
    assert len(wall)==int(m["frames"]) and int(m["flags"])==expected and m["transfer"]=="cuda-gl"
    assert min(wall)>0 and all(float(r["optix_ms"])>0 for r in frames)
    for q,key in [(.5,"wall_p50_ms"),(.95,"wall_p95_ms")]:
        assert abs(wall[math.ceil(q*len(wall))-1]-float(m[key]))<.001
    assert abs(1000*len(wall)/sum(wall)-float(m["mean_fps"]))<.03
    width,height=struct.unpack(">II",(d/"minecraft.png").read_bytes()[16:24])
    assert m["display"]==f"{width}x{height}"
    dest=evidence/folder
    dest.mkdir(parents=True,exist_ok=True)
    for file in ["summary.txt","frames.csv","minecraft.png"]:
        shutil.copy2(d/file,dest/file)
    measurements[folder]=m
    rows.append(f'<tr><th><a href="{folder}/minecraft.png">{name}</a></th><td>{m["display"]}</td><td>{m["internal"]}</td>'
                f'<td>{float(m["mean_fps"]):.1f}</td><td>{float(m["wall_p50_ms"]):.2f}</td>'
                f'<td>{float(m["wall_p95_ms"]):.2f}</td><td><a href="{folder}/frames.csv">{len(wall):,} 帧</a></td></tr>')
for view in ("overview","water","glass","gallery"):
    dest=evidence/"vanilla"
    dest.mkdir(exist_ok=True)
    shutil.copy2(root/"work/instance/vanilla"/(view+".png"),dest/(view+".png"))

optics=(root/"work/optics-final.txt").read_text(encoding="utf-8")
assert "PASS:" in optics and "critical angle" in optics
(evidence/"optics.txt").write_text(optics,encoding="utf-8")
metadata={"game":"Minecraft 1.21.1 / Fabric Loader 0.20.1","device":"GeForce RTX 5060 Laptop GPU",
          "driver":"621.24","jar_sha256":digest(jar),"measurements":measurements}
(evidence/"results.json").write_text(json.dumps(metadata,indent=2,ensure_ascii=False),encoding="utf-8")

reports=[
 ["全景","vanilla/overview.png","overview/minecraft.png","原版","Spectral GI","同一座展馆和同一机位。拖动分界线可以比较水池、树影和彩色玻璃。"],
 ["水焦散","water-no-caustics/minecraft.png","water/minecraft.png","关闭焦散","开启焦散","固定水面相位，观察池底砖缝之间的亮带。折射与吸收在两侧均开启。"],
 ["色散","glass-no-dispersion/minecraft.png","glass/minecraft.png","单一折射率","三波段折射率","染色玻璃的整体透射色来自吸收。色散主要出现在折射边缘，数值测试另外用狭缝和棱镜测量光斑位移。"],
 ["间接光","gallery-no-gi/minecraft.png","gallery/minecraft.png","仅直接光","多次反弹","观察台阶背面、地面、顶棚和远离灯具的墙角。两个画面中的发光方块均参与直接照明。"],
 ["水面折射","vanilla/water.png","water/minecraft.png","原版","Spectral GI","看池底方块和水面的反射随波纹发生的变化。"]
]
template="""<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Spectral GI · 实机验收</title><style>
:root{color-scheme:dark;--bg:#121519;--text:#e7eaf0;--faint:#acb3c0;--border:#373d48;--accent:#88e0cb}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:16px/1.6 'Segoe UI','Microsoft YaHei UI',sans-serif}
main{max-width:1120px;padding:42px 24px 64px;margin:auto}h1,h2{color:#fff;line-height:1.23}h1{font-size:clamp(2rem,4vw,3.2rem);margin:0 0 8px}
h2{font-size:1.45rem;margin:36px 0 12px}p{margin:8px 0 16px;color:var(--faint)}nav{display:flex;gap:8px;flex-wrap:wrap;margin:18px 0 12px}
button{cursor:pointer;border:1px solid var(--border);background:#20252b;color:var(--text);font:inherit;border-radius:6px;padding:5px 14px}
button[aria-pressed=true]{color:#071b16;background:var(--accent);border-color:var(--accent)}a{color:var(--accent);text-underline-offset:4px}
.photo{position:relative;aspect-ratio:16/9;overflow:hidden;background:#15181d;border-radius:5px;--split:50%}.photo img{width:100%;height:100%;display:block;object-fit:cover}
.photo .top,.photo .line,.photo span{position:absolute;top:0;left:0}.photo .top{clip-path:inset(0 calc(100% - var(--split)) 0 0)}.photo .line{left:var(--split);height:100%;border-left:2px solid #fff;filter:drop-shadow(0 0 3px #111)}
.photo span{top:10px;left:10px;background:#101418dc;color:#fff;font-size:14px;padding:3px 11px;border-radius:3px}.photo span.right{left:auto;right:10px}
input[type=range]{width:100%;accent-color:var(--accent);margin:13px 0 0}table{border-collapse:collapse;min-width:750px;width:100%;font-variant-numeric:tabular-nums;font-size:15px}
th,td{padding:9px 10px;border-bottom:1px solid var(--border);text-align:right}th:first-child,td:first-child{text-align:left}thead th{color:var(--faint);font-weight:500}tbody th{font-weight:500}.scroll{overflow-x:auto}
pre{white-space:pre-wrap;overflow-wrap:anywhere;padding:15px 18px;background:#1b2026;border-radius:5px;margin:12px 0;font:13px/1.55 Consolas,monospace}
</style><main><h1>Spectral GI</h1><p>Minecraft Java 1.21.1 · Fabric · OptiX 8.1 · RTX 5060 Laptop GPU</p>
<nav id="modes" aria-label="对比内容"></nav>
<div class="photo" id="photo"><img id="after" src="overview/minecraft.png" alt="开启渲染器"><img class="top" id="before" src="vanilla/overview.png" alt="对照画面"><i class="line" aria-hidden="true"></i><span id="lt">原版</span><span class="right" id="rt">Spectral GI</span></div>
<input id="split" type="range" min="0" max="100" value="50" aria-label="对比图分界线"><p id="detail"></p>
<h2>整帧耗时</h2><p>驱动 621.24，关闭垂直同步。展馆采用固定机位、水面相位及 1024 × 576 内部分辨率，保留全部三项效果和 HDR 降噪。逐项关闭效果的组别列在表尾。1080p 和森林飞行使用自适应分辨率，表内为测量末帧的内部尺寸。P95 表示 95% 的帧在该时间内完成。</p>
<div class="scroll"><table><thead><tr><th>游戏场景</th><th>输出</th><th>内部</th><th>平均 FPS</th><th>中位 ms</th><th>P95 ms</th><th>原始数据</th></tr></thead><tbody>__ROWS__</tbody></table></div>
<p>森林由游戏生成，飞行跨越 __DIST__ 个方块，采样中最多载入 __QUADS__ 个四边形。逐帧 CSV 同时记录游戏整帧时间与原生 GPU 时间。<a href="results.json">全部统计与模组 SHA-256</a></p>
<h2>光学数值测试</h2><p>以下数据直接读取发布版 GPU 内核的线性辐亮度，读取点位于降噪与色调映射之前。平水面的绿色通道和棱镜红蓝质心分别与解析式比较。水下临界角测试使用上下两块不同颜色的发光板。</p><pre>__OPTICS__</pre>
<p><a href="optics.txt">原始数值输出</a> · <a href="../SpectralGI/tools/OpticsCheck.java">测试源码</a> · <a href="../SpectralGI/README.md">实现与复现</a></p>
</main><script>const modes=__MODES__;const el=id=>document.getElementById(id);
function choose(i){const m=modes[i];el('before').src=m[1];el('after').src=m[2];el('before').alt=m[3];el('after').alt=m[4];el('lt').textContent=m[3];el('rt').textContent=m[4];el('detail').textContent=m[5];Array.from(el('modes').children).forEach((b,j)=>b.setAttribute('aria-pressed',String(j===i)));}
modes.forEach((m,i)=>{let b=document.createElement('button');b.type='button';b.textContent=m[0];b.onclick=()=>choose(i);el('modes').append(b);});el('split').oninput=e=>el('photo').style.setProperty('--split',e.target.value+'%');choose(0);</script></html>"""
page=(template.replace("__ROWS__","".join(rows)).replace("__MODES__",json.dumps(reports,ensure_ascii=False))
      .replace("__QUADS__",f'{int(measurements["forest"]["peak_resident_quads"]):,}')
      .replace("__DIST__",measurements["forest"]["flight_distance_blocks"]).replace("__OPTICS__",html.escape(optics.strip())))
(evidence/"index.html").write_text(page,encoding="utf-8")
for r in reports:
    for rel in r[1:3]: assert (evidence/rel).is_file()

world=instance/".minecraft/saves/Spectral Atrium"
archive=out/"SpectralGI-Prism-1.21.1.zip"
files=[instance/"instance.cfg",instance/"mmc-pack.json",instance/".minecraft/options.txt",instance/".minecraft/mods"/jar.name]
files.extend(f for f in world.rglob("*") if f.is_file() and f.name not in ("session.lock","level.dat_old"))
with zipfile.ZipFile(archive,"w",compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
    for file in files: z.write(file,file.relative_to(instance).as_posix())
with zipfile.ZipFile(archive) as z:
    assert z.testzip() is None
    assert z.read(".minecraft/mods/"+jar.name)==jar.read_bytes()
    assert json.loads(z.read("mmc-pack.json"))["components"][0]["version"]=="1.21.1"
print(f"{len(measurements)} verified game runs; {len(files)} instance files; {archive.stat().st_size:,} bytes")
