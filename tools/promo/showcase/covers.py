"""Print the v0.2 launch covers from the two sides of the sakura-stream cut."""
import argparse
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance, ImageFilter, ImageFont

from films import RIVER, decode
from plates import ICE, PAPER, SPECTRUM


def waterline(surface, underwater):
    """A poster composite, not a frame from the renderer or a measurement plate."""
    w, h = surface.size
    x = np.linspace(0, 1, w, dtype='f')
    y = np.linspace(0, 1, h, dtype='f')[:, None]
    level = .565 + .027*np.sin(7*x+1.7) + .007*np.sin(24*x) + .002*np.cos(71*x)
    level += .0008*np.sin(218*x) + .0004*np.cos(357*x)
    depth = y-level
    # Fold a narrow band of the reflections around the meniscus.
    top = ImageEnhance.Color(surface).enhance(1.38)
    top = ImageEnhance.Contrast(top).enhance(1.14)
    shimmer = np.exp(-np.square(depth/.022))*(.085+.018*np.sin(135*x))
    idx = np.clip(((y+.088+shimmer)*h).astype(int), 0, h-1)
    a = np.asarray(top)[idx, np.arange(w)].astype('f')
    b = np.asarray(underwater.resize((w, h), Image.Resampling.LANCZOS,
                                    box=(188, 0, 1972, 1003.5))).astype('f')
    light = np.clip((b.min(axis=2)-115)/95, 0, 1)[..., None]
    b *= [0.73, 1.04, 1.21]+light*[.53, .01, -.49]
    b *= (.23+.77*np.clip((x-.3)*1.95, 0, 1))[None, :, None]
    b += [1, 10, 18]
    b += np.exp(-np.square(depth/.033))[..., None]*[2, 55, 54]
    mask = np.clip(.5+depth*180, 0, 1)[..., None]
    pixels = a*(1-mask)+b*mask
    glint = np.exp(-np.square(depth/.0018))*(.35+.19*np.sin(35*x)+.11*np.sin(150*x))
    pixels += glint[..., None]*[185, 255, 248]
    pixels *= (1-.19*((2*x-1)**2+(2*y-1)**2))[..., None]
    base = Image.fromarray(pixels.clip(0, 255).astype('uint8'))
    bloom = base.point(lambda v: max(0, (v-165)*2)).filter(ImageFilter.GaussianBlur(22))
    return Image.fromarray(np.minimum(255, np.asarray(base)+.44*np.asarray(bloom)).astype('uint8'))


def cover(scene, fonts, zh, narrow=False):
    im = scene.crop((320, 0, 2240, 1440)) if narrow else scene.copy()
    pen = ImageDraw.Draw(im)
    scale = im.width/2560

    def font(size, weight, width=100, chinese=False):
        f = ImageFont.truetype(str(fonts/('NotoSansSC.ttf' if chinese else 'Archivo.ttf')), round(size*scale))
        f.set_variation_by_axes([weight] if chinese else [weight, width])
        return f

    x = 152*scale
    for j, color in enumerate(SPECTRUM):
        pen.rectangle((x+60*j*scale, 990, x+(56+60*j)*scale, 1005), color)
    word = font(92, 760, 114)
    pen.text((x+282*scale, 998), 'SpectralGI', PAPER, word, anchor='lm')
    pen.text((x+330*scale+word.getlength('SpectralGI'), 998), 'v0.2', ICE, font(90, 570), anchor='lm')
    if zh:
        pen.text((x-9, 998+170*scale), '光谱路径追踪', PAPER, font(209, 870, chinese=True), anchor='lm')
    else:
        pen.text((x-7, 1173), 'PATH TRACING', PAPER, font(185, 900, 96), anchor='lm')
    return im


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('clips', type=Path)
    parser.add_argument('out', type=Path)
    parser.add_argument('fonts', type=Path, help='Directory containing the variable Archivo.ttf and NotoSansSC.ttf')
    parser.add_argument('--ffmpeg', default='ffmpeg')
    args = parser.parse_args()
    args.size = (2560, 1440)
    surface, = decode(args, RIVER, 150, 1)
    underwater, = decode(args, RIVER, 77, 1)
    scene = waterline(surface, underwater)
    args.out.mkdir(exist_ok=True, parents=True)
    for lang in ('zh', 'en'):
        shot = cover(scene, args.fonts, lang == 'zh')
        shot.save(args.out/f'SpectralGI-v0.2-{lang}.jpg', quality=94, subsampling=0, optimize=True)
    alternate = cover(scene, args.fonts, True, narrow=True)
    alternate.save(args.out/'SpectralGI-v0.2-zh-4x3.jpg', quality=94, subsampling=0, optimize=True)


if __name__ == '__main__':
    main()
