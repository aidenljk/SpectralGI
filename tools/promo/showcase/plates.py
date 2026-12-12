"""Optical titles, ray diagrams and measured plates for films.py. Coordinates are 1920 x 1080."""
from functools import lru_cache
from math import pi, sin

import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageOps


DARK = (4, 11, 18)
PAPER = (255, 249, 231)
ICE = (119, 237, 224)
SUN = (255, 189, 117)
SPECTRUM = [(106, 139, 255), (67, 232, 194), (255, 192, 68), (255, 95, 70)]
SERIF = 'BASKVILL.TTF'
MONO = 'consola.ttf'


def smooth(x):
    x = max(0, min(1, x))
    return x*x*(3-2*x)


@lru_cache(maxsize=48)
def face(name, size):
    return ImageFont.truetype(name, size)


class Ink:
    def __init__(self, im):
        self.k = im.width / 1920
        self.draw = ImageDraw.Draw(im, 'RGBA')

    def xy(self, x, y):
        return round(x*self.k), round(y*self.k)

    def line(self, pts, color, w=3):
        self.draw.line([self.xy(*p) for p in pts], fill=color, width=max(1, round(w*self.k)), joint='curve')

    def dot(self, x, y, r, color):
        self.draw.ellipse([self.xy(x-r, y-r), self.xy(x+r, y+r)], fill=color)

    def ray(self, a, b, progress, color):
        if progress <= 0:
            return
        t = smooth(progress)
        x, y = (p+(q-p)*t for p, q in zip(a, b))
        self.line([a, (x, y)], (*DARK, 110), 8)
        self.line([a, (x, y)], color, 3)
        for r, opacity in [(28, 38), (16, 96), (8, 255)]:
            self.dot(x, y, r, (*color, opacity))
        self.dot(x, y, 4, PAPER)

    def text(self, x, y, label, size, font=MONO, color=PAPER, alpha=1, anchor='lm', track=0):
        if alpha <= 0:
            return
        f = face(font, round(self.k*size))
        px, py = self.xy(x, y)
        ink = (*color, round(255*alpha))
        if not track:
            self.draw.text((px, py), label, font=f, anchor=anchor, fill=ink)
            return
        widths = [f.getlength(c) for c in label]
        px -= .5*(sum(widths) + (len(label)-1)*track*self.k)
        for c, width in zip(label, widths):
            self.draw.text((px, py), c, font=f, anchor='lm', fill=ink)
            px += width + track*self.k


def opening(im, n, edition=None):
    if n < 19:
        # Three apertures coincide with the actual lancets of the nave.
        x = np.linspace(-960, 960, im.width)
        distance = np.minimum(abs(x), abs(abs(x)-132))
        t = smooth(n/18)
        width = 7 + 56*smooth(n/9) + 780*t**3
        dark = np.clip((distance-width+10)/20, 0, 1)
        mask = Image.fromarray((255*dark[None]).astype('uint8')).resize(im.size)
        im.paste(DARK, (0, 0, *im.size), mask)
    if 49 <= n < 151:
        g = Ink(im)
        fade = smooth((151-n)/16)
        zh = edition == 'zh'
        for j, word in enumerate(('暮色', '之后') if zh else ('AFTER', 'DUSK')):
            f = smooth((n-49-5*j)/21)
            g.text(453+1000*j, 510+22*(1-f), word, 136, 'simsun.ttc' if zh else 'GARA.TTF',
                   alpha=f*fade, track=(72 if zh else 23)+11*smooth((n-50)/100))
        label = {'zh': 'SpectralGI v0.2    /    离线渲染', 'en': 'SpectralGI v0.2    /    OFFLINE RENDER'}
        g.text(960, 899, label.get(edition, 'A SPECTRALGI FILM'), 37 if edition else 28,
               'msyh.ttc' if zh else 'bahnschrift.ttf', alpha=fade*smooth((n-68)/17), track=4 if edition else 9)


def end_card(size, edition, launch=False):
    # The four wavelength paths close onto the two nodes of the project mark.
    y, x = np.mgrid[-1:1:180j, -1:1:320j]
    glow = np.exp(-3*x*x-2*y*y)
    field = Image.fromarray((DARK+glow[..., None]*[4, 14, 20]).astype('uint8')).resize(size)
    night = Image.new('RGB', size, DARK)
    for i in range(72):
        t = smooth((i-5)/22)
        im = Image.blend(night, field, smooth(i/17))
        g = Ink(im)
        left, right = (180+355*t, 465-41*t), (1740-1112*t, 465+53*t)
        for j, color in enumerate(SPECTRUM):
            pts = []
            for s in range(1+round(88*smooth((i-j*.75)/14))):
                u = s/88
                bend = (j-1.5)*sin(pi*u)*(102-90*t)
                pts.append((left[0]+(right[0]-left[0])*u + bend*t, left[1]+(right[1]-left[1])*u-bend))
            if len(pts) > 1:
                g.line(pts, (*color, 44), 12+7*t)
                g.line(pts, color, 3+7*t)
                g.dot(*pts[-1], 6, PAPER)
        g.line([(left[0]-43*t, left[1]-43*t), left], PAPER, 10)
        g.dot(*left, 13*t, PAPER)
        g.dot(*right, 17*t, PAPER)
        g.text(682, 457+22*(1-t), 'SpectralGI', 150, 'GOTHIC.TTF', alpha=smooth((i-17)/12))
        zh = edition == 'zh'
        if launch:
            g.text(960, 276, 'v0.2', 52, 'bahnschrift.ttf', color=ICE, alpha=smooth((i-18)/13), track=5)
        g.text(960, 622, '为 Minecraft Java 版打造的光谱路径追踪器' if zh else 'Spectral path tracing for Minecraft Java',
               38, 'msyh.ttc' if zh else 'bahnschrift.ttf', alpha=smooth((i-22)/12), anchor='mm')
        g.text(960, 850, 'spectralgi.logicneko.com', 39 if launch else 31,
               color=ICE, alpha=smooth((i-27)/10), track=1.6)
        yield Image.blend(night, im, smooth((71-i)/9)) if i > 62 else im


def read_plate(root, integrator, seconds, seed):
    """Read the renderer's uncompressed FLOAT BGR scanlines, not denoised or graded PNGs."""
    settings = dict(s.split('=', 1) for s in (root/'render.txt').read_text('utf-8').splitlines() if '=' in s)
    if (settings['resolution'] != '480x270' or settings['denoiser'] != 'NONE'
            or settings['strict'] != 'true' or settings['volumes'] != 'true'
            or settings['gpu_used'] != 'true' or settings['cpu_used'] != 'false'
            or settings['radiance_clamp'] != 'off' or settings['manifold_sampling'] == 'true'
            or settings['pixel_filter'] != 'gaussian radius 1.5 (all integrators)'
            or int(settings['camera_medium'], 16) & 255 != 3
            or ('seed' in settings and int(settings['seed']) != seed)
            or not settings['integrator'].startswith(integrator)
            or settings['dispersion'] != 'true' or not seconds-.05 <= float(settings['seconds']) <= seconds+1):
        raise ValueError(f'Not a matched {seconds} s water-dispersion-off run: {root}')
    f = root/'beauty.exr'
    rows = np.fromfile(f, dtype='<f4', offset=f.stat().st_size - 270*(480*12+8)).reshape(270, -1)
    hdr = rows[:, :2].view('<i4')
    if not (np.array_equal(hdr[:, 0], np.arange(270)) and (hdr[:, 1] == 480*12).all()
            and np.isfinite(rows[:, 2:]).all()):
        raise ValueError(f'Invalid scanlines: {f}')
    rgb = rows[:, 2:].reshape(270, 3, 480)[:, ::-1].transpose(0, 2, 1).astype(float)
    count = int(settings['gpu_samples_per_pixel' if integrator == 'PATH' else 'gpu_iterations'])
    if count <= 0 or not rgb.mean() > 0:
        raise ValueError(f'Empty render: {root}')
    return rgb, count


def raw(folder, arm, seed):
    root = folder / arm / 'spectralgi' / 'renders' / f'reef-{seed}'
    return read_plate(root, 'ADAPTIVE (consistent:', 22, seed)[0]


def stair_reference(folder):
    # Pool the three independent PT images by sample count, not by elapsed time.
    images, counts = [], []
    for seed, seconds in [(5549, 60), (8513, 60), (16271, 120)]:
        root = folder / f'path-{seed}' / 'spectralgi' / 'renders' / f'cmp-path-{seconds}'
        rgb, n = read_plate(root, 'PATH', seconds, seed)
        images.append(rgb)
        counts.append(n)
    return np.average(images, axis=0, weights=counts)


def display(rgb, exposure):
    x = np.maximum(0, rgb*exposure)
    y = np.minimum(1, (x*(2.51*x+.03))/(x*(2.43*x+.59)+.14))
    srgb = np.where(y <= .0031308, 12.92*y, 1.055*y**(1/2.4)-.055)
    return Image.fromarray(np.rint(srgb*255).astype('uint8'))


def reef_pair(folder, arm):
    # Same statistic as PRISM bench/reef.py. The tile overlay is *not* a
    # recording of Adaptive decisions: it visualizes differences between seeds.
    y = np.array([.2126, .7152, .0722])
    errors = []
    for first, second in ((7, 1009), (42, 4093)):
        a, b = raw(folder, arm, first), raw(folder, arm, second)
        if first == 7:
            plate = display(a, 1.012)
        mean = ((a+b)*.5) @ y
        if np.array_equal(a, b) or not mean.mean() > 0:
            raise ValueError(f'{arm}: need two independent, non-black renders')
        errors.append(.5*((a-b)**2 @ y)/(mean**2 + (.02*mean.mean())**2))
    return plate, np.mean(errors, axis=0)


def heatmap(errors):
    # Use the actual area of the last (14-pixel) row of tiles.
    tiles = np.array([[errors[y:y+16, x:x+16].mean() for x in range(0, 480, 16)] for y in range(0, 270, 16)])
    lo, hi = np.percentile(tiles, [10, 95])
    tone = np.clip((tiles-lo)/max(1e-10, hi-lo), 0, 1)
    heat = np.array(ICE) + (np.array(SUN)-ICE)*tone[..., None]
    return Image.fromarray(heat.astype('uint8')).resize((480, 272), Image.Resampling.NEAREST).crop((0, 0, 480, 270))


def comparison(args, plates, labels, steps, zh):
    stairs = len(plates) == 3
    panel, gap, top = (552, 36, 327) if stairs else (840, 48, 313)
    height = panel * 9/16
    k = args.size[0]/1920
    scale = panel/max(v for _, v in labels) if stairs else None
    still = Image.new('RGB', args.size, DARK)
    for j, image in enumerate(plates):
        at = (round((96+j*(panel+gap))*k), round(top*k))
        still.paste(image.resize((round(panel*k), round(height*k)), Image.Resampling.LANCZOS), at)
    for i in range(steps):
        im = still.copy()
        g = Ink(im)
        for j, (lab, value) in enumerate(labels):
            x = 96+j*(panel+gap)
            color = (SUN, ICE, PAPER)[j]
            a = smooth((i-j*4)/10)
            g.text(x, 266, lab, 39, 'msyhbd.ttc' if zh else 'bahnschrift.ttf', alpha=a)
            g.line([(x, top-10), (x+panel*a, top-10)], color, 3)
            if not stairs:
                g.text(x+panel, 266, value, 44, color=color, alpha=a, anchor='rm')
                continue
            # Mark row two, column four. The bars share a zero and a scale;
            # only the pictures pass through the display curve.
            t = smooth((i-9)/14)
            for u, dx in ((x+.75*panel, 1), (x+panel-2, -1)):
                for v, dy in ((top+height/3, 1), (top+2*height/3, -1)):
                    corner = [(u+dx*25*t, v), (u, v), (u, v+dy*25*t)]
                    g.line(corner, (*DARK, round(225*t)), 9)
                    g.line(corner, (*PAPER, round(255*t)), 4)
            t = smooth((i-18)/21)
            g.line([(x, 687), (x+panel, 687)], (*color, 52), 7)
            g.line([(x, 687), (x+t*scale*value, 687)], color, 7)
            g.text(x, 756, f'Y  {value:.4f}', 48, color=color, alpha=t)
        yield im


def diagram(g, part, i):
    if part == 0:
        path = [(224, 723), (987, 788), (593, 559), (957, 368)]
        for j, (a, b) in enumerate(zip(path, path[1:])):
            g.ray(a, b, (i-13-j*26)/26, (ICE, PAPER, SUN)[j])
        g.dot(*path[0], 11, ICE)
    elif part == 1:
        # From one incident direction to a shared endpoint in water.
        eye = (285, 278)
        solve = smooth((i-68)/45)
        g.draw.rectangle([g.xy(116, 515), g.xy(1804, 808)], (9, 43, 58, 152))
        g.line([(116, 515), (1804, 515)], (*ICE, 192), 2)
        if not solve:
            g.ray(eye, (950, 515), (i-9)/23, PAPER)
        for j, color in enumerate(SPECTRUM):
            offset = (j-1.5)*118
            interface = (950-offset*solve, 515)
            point = (1250+offset*(1-solve), 760)
            if solve:
                g.line([eye, interface], color, 4)
                g.dot(*interface, 6, color)
            g.ray(interface, point, (i-32-j*2)/22, color)
        g.dot(*eye, 11, PAPER)
        if solve:
            g.dot(1250, 760, 38*solve, (*ICE, 51))
            g.dot(1250, 760, 12*solve, PAPER)
    elif part == 3:
        end = 259+1410*smooth((i-12)/68)
        g.line([(259, 577), (end, 577)], (*ICE, 56), 170)
        for y in [492, 662]:
            g.line([(259, y), (end, y)], (*ICE, 168), 2)
        for j in range(67):
            x, y = 286+j*407 % 1357, 283+(j*217+j*j*43) % 520
            inside = abs(y-577) < 85 and x < end
            if inside:
                g.dot(x, y, 21, (*SUN, 46))
            g.dot(x, y, 8 if inside else 4, SUN if inside else (*PAPER, 146))
        g.ray((259, 577), (1669, 577), (i-12)/68, ICE)
        g.dot(259, 577, 10, PAPER)


def walkthrough(args, decode):
    zh = args.edition == 'zh'
    def tr(en, cn):
        return cn if zh else en

    before, error0 = reef_pair(args.reef, 'control')
    after, error1 = reef_pair(args.reef, 'beam')
    delta = 100*(1-error1.mean()/error0.mean())
    noon = [raw(args.noon, arm, seed) for arm in ('legacy-beam', 'beam') for seed in (23, 2017)]
    means = [np.mean(noon[j:j+2], axis=0) for j in (0, 2)]
    means.append(stair_reference(args.noon))
    levels = [(rgb[90:180, 360:] @ [.2126, .7152, .0722]).mean() for rgb in means]
    rows = np.genfromtxt(args.flight/'frames.csv', delimiter=',', names=True)
    ms = rows['optix_ms']
    if (len(ms) != 900 or not np.all(np.isfinite(ms) & (ms > 0))
            or not np.all(np.diff(rows['render_frame']) == 1) or 'quads' in rows.dtype.names):
        raise ValueError('Expected a continuous 900-frame GPU trace without a screenshot burst')
    forest = ImageOps.fit(Image.open(args.flight/'minecraft.png').convert('RGB'), args.size)
    # Label measured plates separately from ray diagrams. All table values
    # and the GPU chart come from the runs supplied to this invocation.
    chapters = [
        (144, '01    /    PATH TRACING', tr('A path to the window', '从镜头到窗外'),
         tr('Trace a ray back from the camera. It can bounce off\nthe floor and a pillar before reaching the light.',
            '从镜头出发，反向追踪一条光线。\n它可以经过地面和石柱的反射，抵达窗外的光源。')),
        (144, '02    /    PRISM', tr('Four wavelengths, one point', '四个波长，一个散射点'),
         tr('Water bends each wavelength by a different amount.\nPRISM tries to reconnect them at one scattering point.',
            '光从空气进入水中，不同波长的折射角不同。\nPRISM 尝试让它们在同一个散射点重合。')),
        (144, '03    /    ADAPTIVE', tr('Where noise gathers', '噪声聚集在哪里？'),
         tr('Each 16 × 16 tile weighs variance against cost to choose\npath tracing or a bidirectional estimator.',
            '每块 16 × 16 像素分别估计方差和耗时，\n再选择路径追踪或双向估计。')),
        (120, '04    /    CAUSTICS', tr('Below the surface', '水下的焦散'),
         tr('Random paths rarely find the refracted sun.\nIn water, we gather scattered photons along the viewing ray.',
            '随机路径很难命中折射后的太阳。\n在水下，我们沿视线收集附近的散射光子。')),
        (168, '05    /    REEF', tr('Paired relative MSE', '配对相对均方误差'),
         tr(f'On this reef, variation across two seed pairs fell by {delta:.1f}%.\nThe beam also changes the photon budget and radius.',
            f'在这处礁石，两组随机种子间的差异平均下降 {delta:.1f}%。\n光束方案也调整了光子预算和半径。')),
        (120, '06    /    SURFACE MERGING', tr('Light on the wrong wall', '墙上的亮线从哪来？'),
         tr('Different seeds can share a bias. On the left, photons\nfrom the steps leaked onto the wall.',
            '换了随机种子，偏差可能还在。\n左图中，台阶上的光子被误算到了侧壁上。')),
        (144, '07    /    REAL TIME', tr('A different budget', '游戏中，预算按帧计算'),
         tr('The real-time preset watches GPU time. Sustained overload\ncan reduce path depth or internal resolution.',
            '实时自适应跟踪 GPU 帧时。持续超出预算时，\n它会减少反弹次数或降低内部分辨率。')),
    ]
    w, h = args.size
    strip = np.interp(np.linspace(0, 1, h), [0, .17, .32, .65, .83, 1], [219, 144, 24, 28, 195, 244])
    shade = Image.fromarray(strip.astype('uint8')[:, None]).resize(args.size)
    scale = 206/max(18, ms.max())
    chart = [(106+1636*j/899, 744-scale*v) for j, v in enumerate(ms)]
    p50, p95 = np.percentile(ms, [50, 95], method='inverted_cdf')  # Benchmark.java: nearest rank
    timing = f'GPU     P50  {p50:.2f} ms      P95  {p95:.2f} ms'
    for part, (length, label, title, body) in enumerate(chapters):
        legend = tr('RAY DIAGRAM', '光路示意')
        if part == 0:
            frames = decode(args, 'cathedral-nave', 14, length)
        elif part == 1:
            legend = tr('RAY DIAGRAM   /   NOT TO SCALE', '光路示意   /   色散幅度已夸大')
            frames = decode(args, 'harbor-glide', 23, length)
        elif part == 2:
            legend = tr('SEED DIFFERENCE   /   WARMER = HIGHER', '种子间差异   /   暖色更大')
            base = before.resize(args.size, Image.Resampling.LANCZOS)
            mapped = Image.blend(base, heatmap(error0).resize(args.size, Image.Resampling.NEAREST), .67)
            frames = (base.copy() for _ in range(length))
        elif part == 3:
            frames = decode(args, 'sakura-stream', 1, length)
        elif part == 4:
            legend = tr('480 × 270    /    22 s PER SEED', '480 × 270    /    每个种子 22 秒')
            labs = [(tr('Control', '对照组'), f'{error0.mean():.5f}'), (tr('Camera beam', '相机光束'), f'{error1.mean():.5f}')]
            frames = comparison(args, [before, after], labs, length, zh)
        elif part == 5:
            legend = tr('MEAN LUMINANCE    /    MARKED AREA', '方框内的平均亮度')
            labs = [(tr('Distance only', '只判断距离')+'   /   2 × 22 s', levels[0]),
                    (tr('Surface check', '检查接收面')+'   /   2 × 22 s', levels[1]),
                    (tr('Independent PT', '独立路径追踪')+'   /   240 s', levels[2])]
            frames = comparison(args, [display(rgb, .537) for rgb in means], labs, length, zh)
        else:
            legend = tr('RTX 5060 LAPTOP    /    900 FRAMES', 'RTX 5060 LAPTOP    /    900 帧')
            frames = (forest.copy() for _ in range(length))
        for i, im in enumerate(frames):
            if part == 2:
                edge = round(w*smooth((i-17)/85))
                if edge:
                    im.paste(mapped.crop((0, 0, edge, h)))
            if part not in (4, 5):
                im.paste(DARK, (0, 0, w, h), shade)
            g = Ink(im)
            if part == 6:
                g.draw.rectangle([g.xy(78, 490), g.xy(1842, 816)], (*DARK, 204))
                count = max(2, round(900*smooth((i-8)/105)))
                g.line(chart[:count], ICE, 3)
                g.dot(*chart[count-1], 6, PAPER)
                budget = 744-scale*15
                g.line([(106, budget), (1742, budget)], SUN, 2)
                g.text(1818, budget-24, '15 ms', 32, color=SUN, anchor='rm')
                g.text(106, 770, timing, 32)
                g.text(1818, 770, f'{count:03d} / 900', 32, color=ICE, anchor='rm')
            elif part == 2:
                x = edge / g.k
                if 0 < edge < w:
                    g.line([(x, 238), (x, 814)], PAPER, 3)
            else:
                diagram(g, part, i)
            t = smooth(i/12)
            g.text(96, 79, label, 30, color=ICE)
            g.text(1824, 79, legend, 28, 'msyh.ttc' if zh else MONO, anchor='rm')
            g.text(92, 168+19*(1-t), title, 72 if zh else 89, 'msyhbd.ttc' if zh else SERIF, alpha=t)
            for j, line in enumerate(body.splitlines()):
                g.text(960, 897+61*j, line, 47 if zh else 49, 'msyh.ttc' if zh else 'bahnschrift.ttf',
                       alpha=smooth((i-4)/10)*smooth((length-i)/6), anchor='mm')
            if part == 6 and length-i <= 12:
                im = Image.blend(Image.new('RGB', args.size, DARK), im, smooth((length-i)/12))
            yield im
