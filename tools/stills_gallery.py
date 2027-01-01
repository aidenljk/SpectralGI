"""Optional, offline contact sheet. Link only the last published take of each shot."""
from __future__ import annotations

from html import escape
from pathlib import Path
import os
import re


STYLE = """
:root{color-scheme:dark;background:#121316;color:#ebe9e1;font:16px/1.6 system-ui,"Microsoft YaHei",sans-serif}
*{box-sizing:border-box}
body{max-width:1490px;margin:0 auto;padding:3.25rem 4.8% 5rem}
header,footer,.line,.links{display:flex;align-items:baseline;justify-content:space-between;flex-wrap:wrap;gap:.5em 1.6em}
h1,h2{font:400 clamp(1.55em,3vw,2.65em)/1.35 Georgia,"Songti SC","SimSun",serif;margin:0}
h2{font-size:clamp(1.4em,2.3vw,2em)}
header{border-bottom:1px solid #414145;padding-bottom:1.45rem}
.brand,.number,small,footer{font:400 .85em/1.65 ui-monospace,Consolas,monospace;font-variant-numeric:tabular-nums}
.brand,.number,a{color:#e2c593}
.brand,.number{letter-spacing:.1em}
.brand{margin-bottom:.65em}
article{margin:2.6rem auto 0}
img{width:100%;display:block;object-fit:contain;max-height:85vh;background:#090909}
.line{margin-top:1.2rem}
.number{margin-right:.8rem;font-size:.59em;vertical-align:.16em}
small,p,footer{color:#b3b2b4}
p{font-size:.94em;max-width:78ch;margin:.4rem 0}
a{text-decoration:none}
a:hover,a:focus-visible{text-decoration:underline;outline-color:#f4d8aa}
.links{justify-content:flex-start;font-size:.86em;margin-top:.8rem}
.waiting,footer{border-top:1px solid #343438}
.waiting{margin-top:1.7rem}
.waiting h2{font:400 1.04em/1.5 system-ui;color:#c6c5c0}
.waiting .number{font-size:.83em}
.proof{margin:1.5rem 0 2rem;padding:1.2rem;background:#181a1e;border:1px solid #35383e}
.proof .line{margin:0 0 1rem}
.sample{position:relative;width:min(480px,100%);aspect-ratio:16/9;background:#090909;display:grid;place-items:center}
.sample span{position:absolute;inset:0;background:no-repeat center/contain transparent}
.sample small{padding:.85rem}
footer{margin-top:3.5rem;padding-top:1.2rem}
"""


def write(root: Path, state: dict, report):
    """Regenerate after publication. All URLs are relative to the local output directory."""
    cn = state["gallery"] == "zh"

    def tr(en, zh):
        return zh if cn else en

    states = {
        "pending": tr("Queued", "待渲染"), "running": tr("Rendering", "渲染中"),
        "paused": tr("Paused", "已暂停"), "failed": tr("Failed", "渲染失败"),
        "interrupted": tr("Interrupted", "已中断"), "done": tr("Check files", "需检查输出"),
    }
    files = {
        "final.png": tr("Full resolution", "原尺寸 PNG"),
        "color.exr": tr("Nonnegative linear RGB", "非负线性 RGB"),
        "beauty.exr": tr("Signed linear EXR", "原始有符号 EXR"),
        "denoised.exr": tr("Denoised EXR", "降噪 EXR"),
        "weather.exr": tr("Weather layer", "降水图层"),
        "composite.exr": tr("Composite EXR", "合成 EXR"),
        "render.txt": tr("Render settings", "渲染参数"),
    }
    images, queue, active = [], [], []
    for n, (name, job) in enumerate(state["jobs"].items(), 1):
        meta = state["labels"].get(name, {})
        heading = f'<h2><span class="number">{n:02}</span>{escape(meta.get("title", name))}</h2>'
        caption = escape(meta.get("caption", ""))
        path = job["takes"][-1] if job["takes"] else ""
        info = None
        if job["state"] == "done" and re.fullmatch(r"[a-zA-Z0-9_-]+", path):
            folder = root / "spectralgi" / "renders" / path
            info = report(folder, job.get("expected", {"samples": job["samples"]}))
        if not info:
            status = states[job["state"]]
            if (job["state"] == "running" and re.fullmatch(r"[a-zA-Z0-9_-]+", path)
                    and job.get("expected", {}).get("output") != "exr"):
                waiting = tr("Waiting for the first progress report", "等待首次进度报告")
                explanation = tr("Refresh for the latest camera image, about every 30 seconds. "
                                 "Before denoising and precipitation.",
                                 "约每 30 秒更新一张小样，刷新页面即可查看。小样未经降噪，尚未合成降水。")
                preview = f"spectralgi/renders/{path}/preview.png"
                active.append(f'<article class="proof"><div class="line">{heading}<small>{status}</small></div>'
                              f'<div class="sample"><small>{waiting}</small>'
                              f'<span style="background-image:url({preview})" role="img" aria-label="{explanation}"></span>'
                              f'</div><p>{explanation}</p></article>')
                continue
            queue.append(f'<article class="waiting"><div class="line">{heading}<small>{status}</small></div></article>')
            continue
        href = "spectralgi/renders/" + path + "/"
        data = " · ".join(escape(v) for v in (
            info.get("resolution", "").replace("x", " × "), f'{job["samples"]:,} spp',
            info.get("integrator", ""), info.get("denoiser", "")
        ) if v)
        links = "".join(f'<a href="{href}{key}">{title}</a>' for key, title in files.items() if (folder / key).is_file())
        image = ""
        if (folder / "final.png").is_file():
            image = (f'<a href="{href}final.png"><img loading="lazy" decoding="async" '
                     f'src="{href}final.png" alt="{escape(meta.get("title", name))}"></a>')
        images.append(f'<article>{image}<div class="line">{heading}<small>{data}</small></div>'
                      f'<p>{caption}</p><div class="links">{links}</div></article>')
    title = tr("SpectralGI · Stills", "SpectralGI · 光谱影集")
    lang = tr("en", "zh-CN")
    instruction = tr("Refresh after each render. Select an image for the full PNG.",
                     "每张成片完成后刷新本页。点击画面可查看原尺寸 PNG。")
    count = f'{len(images)} / {len(state["jobs"])} ' + tr("finished", "已完成")
    page = f"""<!doctype html>
<html lang="{lang}">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src 'self' file:; style-src 'unsafe-inline'">
<title>{title}</title><style>{STYLE}</style>
<header><div><div class="brand">SPECTRALGI &nbsp;/&nbsp; MINECRAFT</div>
<h1>{tr('Spectral stills', '光谱影集')}</h1></div><small>{count}</small></header>
<p>{instruction}</p>
<main>{''.join(active)}{''.join(images)}{''.join(queue)}</main>
<footer><span>{count}</span><a href="queue.json">{tr("Queue record", "队列记录")}</a></footer>
</html>
"""
    temp = root / "index.html.new"
    temp.write_text(page, encoding="utf-8")
    os.replace(temp, root / "index.html")
