"""The transition and matched in-game plates in the 24 fps SpectralGI v0.2 film."""
from math import pi, sin

import numpy as np
from PIL import Image

from plates import DARK, ICE, MONO, PAPER, SERIF, SPECTRUM, SUN, Ink, smooth


def matched_burst(old, new, pan):
    """Reject unrelated camera tracks before encoding either side of the comparison."""
    tracks = []
    keys = ('eye_x', 'eye_y', 'eye_z', 'forward_x', 'forward_y', 'forward_z',
            'tan_half_fov', 'internal_width', 'internal_height')
    for root in (old, new):
        rows = np.genfromtxt(root/'frames.csv', delimiter=',', names=True)
        if (len(rows) < 32 or not np.all(np.diff(rows['render_frame']) == 1)
                or sorted(root.glob('burst-*.png')) != [root/f'burst-{i:03d}.png' for i in range(32)]):
            raise ValueError(f'Expected a continuous 32-frame capture: {root}')
        data = np.column_stack([rows[k][-32:] for k in keys])
        yaw = np.unwrap(np.arctan2(-data[:, 3], data[:, 5]))
        if (not np.isfinite(data).all() or not np.allclose(np.diff(np.degrees(yaw)), pan/60, atol=.00025)
                or np.ptp(data[:, [0, 1, 2, 4, 6, 7, 8]], axis=0).max() > .0001):
            raise ValueError(f'Expected a pure {pan} degree/s pan: {root}')
        tracks.append(data)
    if old.resolve() == new.resolve() or not np.array_equal(*tracks):
        raise ValueError('Need two different runs with identical poses, projection and resolution')
    return old, new


def bridge(args):
    # The four attacks of the score open into a spectrum and meet at the next downbeat.
    zh = args.edition == 'zh'
    y, x = np.mgrid[-1:1:180j, -1:1:320j]
    night = Image.new('RGB', args.size, DARK)
    for i in range(72):
        t = smooth(i/33)
        glow = np.exp(-11*(x-.54*(2*t-1))**2 - 18*(y-.22)**2)
        field = Image.fromarray((DARK + glow[..., None]*[7, 25, 31]).astype('uint8')).resize(args.size)
        im = Image.blend(night, field, smooth(i/14))
        g = Ink(im)
        for j, color in enumerate(SPECTRUM):
            pts = []
            for k in range(1+round(144*smooth((i-3*j)/24))):
                u = k/144
                spread = 36*(j-1.5)*sin(pi*u)*(1-smooth((i-34)/23))
                pts.append((440+1040*u, 655+spread))
            if len(pts) > 1:
                g.line(pts, color, 3)
                g.dot(*pts[-1], 5, PAPER)
        g.text(960, 460+15*(1-t), '光是怎样抵达镜头的？' if zh else 'How does light reach the camera?',
               90 if zh else 99, 'simsun.ttc' if zh else SERIF, alpha=smooth((i-5)/14), anchor='mm')
        yield Image.blend(im, night, smooth((i-61)/10)) if i > 61 else im


def crop(root, frame, box):
    with Image.open(root/f'burst-{frame:03d}.png') as im:
        if im.size != (2560, 1600):
            raise ValueError(f'Wrong display size for the measured crop: {root}')
        return im.crop(box).convert('RGB')


def forest(args, leaves, pines):
    zh = args.edition == 'zh'
    w, h = args.size
    left, right = [crop(d, 31, (0, 20, 2560, 1460)).resize(args.size, Image.Resampling.LANCZOS)
                   for d in leaves]
    night = Image.new('RGB', args.size, DARK)
    ramp = np.interp(np.arange(h)/h, [.66, .86, 1], [0, 180, 228]).astype('uint8')
    shade = Image.fromarray(ramp[:, None]).resize(args.size)
    for i in range(96):
        split = 1-smooth((i-17)/52)
        im = right.copy()
        if split:
            im.paste(left.crop((0, 0, round(w*split), h)))
        im.paste(DARK, (0, 0, w, h), shade)
        g = Ink(im)
        if 0 < split < 1:
            g.line([(1920*split, 0), (1920*split, 835)], PAPER, 3)
        g.text(96, 935, 'v0.1.0', 55, color=SUN, alpha=smooth((split-.09)/.11))
        g.text(1824, 935, 'v0.2', 55, color=ICE, anchor='rm', alpha=smooth((.91-split)/.11))
        g.text(960, 903, '林下的光   /   同机位实测' if zh else 'Under the canopy   /   In game',
               49 if zh else 57, 'msyhbd.ttc' if zh else SERIF, anchor='mm')
        g.text(960, 977, 'DLSS RR   /   7 区块   /   12 次反弹' if zh else 'DLSS RR   /   7 CHUNKS   /   12 BOUNCES',
               30, 'msyh.ttc' if zh else MONO, color=ICE, anchor='mm')
        yield Image.blend(night, im, smooth(i/8)) if i < 8 else im

    # Repeat each original frame exactly three times. No interpolation or temporal filter.
    panel = round(350*w/2560*3), round(290*w/2560*3)
    layout = night.copy()
    g = Ink(layout)
    g.text(96, 79, '08    /    IN GAME', 30, color=ICE)
    g.text(1824, 79, '32 帧慢放   /   DLSS 光线重建' if zh else '32 FRAMES   /   SLOW MOTION   /   DLSS RR',
           28, 'msyh.ttc' if zh else MONO, anchor='rm')
    g.text(92, 168, '留意松枝之间的空隙' if zh else 'Watch the gaps between the branches',
           72 if zh else 84, 'msyhbd.ttc' if zh else SERIF)
    for cx, version, color in [(540, 'v0.1.0', SUN), (1380, 'v0.2', ICE)]:
        g.line([(cx-394, 243), (cx+394, 243)], color, 4)
        g.text(cx, 968, version, 50, color=color, anchor='mm')
    for i in range(32):
        im = layout.copy()
        for d, cx in zip(pines, (540, 1380)):
            pane = crop(d, i, (1400, 630, 1750, 920)).resize(panel, Image.Resampling.NEAREST)
            im.paste(pane, (round(cx*w/1920)-panel[0]//2, round(h*253/1080)))
        for _ in range(3):
            yield im
