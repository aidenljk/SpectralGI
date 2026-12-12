"""After dusk (32 s), How light travels (44 s) and the v0.2 launch cut (84 s), at 24 fps."""
import argparse
import shutil
import subprocess
from itertools import chain
from pathlib import Path

import numpy as np
from PIL import Image

from launch import bridge, forest, matched_burst
from plates import DARK, end_card, opening, smooth, walkthrough
from score import score


NAVE, CAVE, SEA, PORT, RIVER = 'cathedral-nave', 'grotto-push', 'harbor-glide', 'harbor-village', 'sakura-stream'
# Match the bright verticals in three close-ups to the lighthouse, then let the
# wider shots breathe. In the cave, cut on action instead of flying through walls.
# Source, first frame, duration, centre crop as a fraction of the original width.
CUTS = [
    (NAVE, 143, 24, .58), (CAVE, 214, 12, .74), (RIVER, 47, 12, .50),
    (SEA, 39, 108, 1), (PORT, 63, 84, 1), (NAVE, 10, 120, 1),
    (CAVE, 12, 72, 1), (CAVE, 135, 36, 1), (CAVE, 180, 36, 1),
    (RIVER, 19, 96, 1), (RIVER, 137, 96, 1),
]


def decode(args, shot, first, count, crop=1):
    """Input is intra-only 24 fps, graded, limited-range BT.709 ProRes."""
    w, h = args.size
    if shot == RIVER and first < 128 <= first + count - 1:
        raise ValueError('The stream changes exposure at frame 128')
    # Shape the midtones, keeping windows and lanterns below the white clip.
    gamma, saturation = {
        NAVE: (1.07, 1.09), SEA: (1.23, 1.06), PORT: (1.45, 1.12),
        CAVE: (1.02, .96), RIVER: (1.26, .79) if first < 128 else (1.19, 1.05),
    }[shot]
    offset = -242 if shot == CAVE and crop < 1 else 0
    transform = (f'crop={round(crop*80)*32}:{round(crop*80)*18}:(iw-ow)/2{offset:+d}:(ih-oh)/2,'
                 f'scale={w}:{h}:flags=lanczos:in_color_matrix=bt709:out_color_matrix=bt709,'
                 f'format=yuv444p,eq=gamma={gamma}:gamma_weight=0.86:saturation={saturation},'
                 'scale=in_color_matrix=bt709:in_range=tv:out_range=pc,format=rgb24')
    command = [args.ffmpeg, '-nostdin', '-v', 'error', '-threads', '3', '-ss', f'{first/24:.8f}',
               '-i', str(args.clips / (shot + '.mov')), '-filter_threads', '3', '-vf', transform,
               '-frames:v', str(count), '-f', 'rawvideo', '-']
    with subprocess.Popen(command, stdout=subprocess.PIPE) as reader:
        for i in range(count):
            raw = reader.stdout.read(3*w*h)
            if len(raw) != 3*w*h:
                raise ValueError(f'{shot}: missing frame {first+i}')
            yield Image.frombytes('RGB', args.size, raw)
        if reader.wait():
            raise RuntimeError(f'Failed to decode {shot}')


def waterline(size, t):
    # A receding meniscus, not a dissolve between the discontinuous camera media.
    x, y = np.meshgrid(np.linspace(0, 6.28, 640), np.linspace(0, 1, 360))
    level = 1.26*t - .13 + .032*np.sin(3*x+7*t) + .012*np.sin(9*x-11*t)
    m = np.clip((level-y)*8 + .5, 0, 1)
    return Image.fromarray((255*m*m*(3-2*m)).astype('uint8')).resize(size, Image.Resampling.BILINEAR)


def showcase(args, edition=None):
    night = Image.new('RGB', args.size, DARK)
    at = 0
    for shot, first, length, crop in CUTS:
        # For a transition, use moving handles from the outgoing shot. The two
        # edits at the surface use frames 19..124 and 137..232, never 128.
        overlap = {240: 20, 600: 10}.get(at, 0)
        if overlap:
            outgoing = decode(args, previous, stop, overlap)
        for i, im in enumerate(decode(args, shot, first, length, crop)):
            n = at + i
            if i < overlap:
                t = (i+1)/overlap
                if n < 300:
                    # The light in the windows arrives before the stone.
                    mask = im.convert('L').point(lambda y: 255*smooth((t-.36*(1-y/255))/.64))
                else:
                    mask = waterline(im.size, t)
                im = Image.composite(im, next(outgoing), mask)
            if n < 156:
                opening(im, n, edition)
            if 495 < n < 512:
                im = Image.blend(night, im, .19+.81*smooth(abs(n-503.5)/8))
            if n >= 671:
                # Leave the highlights of the stream suspended as the mark draws in.
                t = (696-n)/25
                mask = im.convert('L').point(lambda y: 255*smooth((t-.35*(1-y/255))/.65))
                im = Image.composite(im, night, mask)
            yield im
        if overlap:
            next(outgoing, None)  # check decoder exit
        previous, stop = shot, first + length
        at += length


def web_copy(master, directory, ffmpeg):
    """Make a seekable site copy under the static host's 25 MiB asset limit."""
    directory.mkdir(exist_ok=True, parents=True)
    stem = master.stem.removeprefix('SpectralGI-')
    tech = stem.startswith('Explained-')
    rate = 3700 if tech else 5150
    keyframes = '0,6,12,18,23,30,35,41' if tech else '0,2,6.5,10,15,21,25,29'
    partial = directory / (stem + '.part.mp4')
    subprocess.run([ffmpeg, '-nostdin', '-v', 'error', '-y', '-threads', '3', '-i', str(master),
                    '-vf', "scale='min(iw,1920)':-2:flags=lanczos", '-pix_fmt', 'yuv420p',
                    '-c:v', 'libx264', '-preset', 'medium', '-threads', '8', '-crf', '19',
                    '-maxrate', f'{rate}k', '-bufsize', f'{rate*2}k', '-g', '48',
                    '-force_key_frames', keyframes, '-c:a', 'copy', '-movflags', '+faststart',
                    str(partial)], check=True)
    if partial.stat().st_size >= 25*1024*1024:
        raise ValueError(f'{partial} exceeds the web asset limit')
    partial.replace(directory / (stem + '.mp4'))
    shutil.copyfile(master.with_suffix('.webp'), directory / (stem + '.webp'))


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('clips', type=Path)
    ap.add_argument('out', type=Path)
    ap.add_argument('edition', choices=['film', 'zh', 'en'])
    ap.add_argument('--width', type=int, default=2560)
    ap.add_argument('--crf', type=int, default=16)
    ap.add_argument('--ffmpeg', default='ffmpeg')
    ap.add_argument('--web', type=Path, help='Also make a chapter-indexed web copy and poster here')
    ap.add_argument('--reef', type=Path, help='ReefBench parent with control and beam folders')
    ap.add_argument('--noon', type=Path, help='Stairwell parent with legacy-beam, beam and three PT references')
    ap.add_argument('--flight', type=Path, help='Adaptive benchmark directory with frames.csv and minecraft.png')
    ap.add_argument('--launch', type=Path, nargs=4, metavar=('LEAVES_OLD', 'LEAVES_NEW', 'PAN_OLD', 'PAN_NEW'),
                    help='Make the bilingual launch cut using two pairs of in-game QA result directories')
    args = ap.parse_args()
    tech = args.edition != 'film'
    if args.launch and (not tech or args.web):
        ap.error('--launch requires zh or en and is separate from the two --web films')
    if tech and not all((args.reef, args.noon, args.flight)):
        ap.error('the measured cut needs --reef, --noon and --flight')
    if args.width < 640 or args.width % 32:
        ap.error('width must be a multiple of 32, at least 640')
    args.size = args.width, args.width*9//16
    args.out.mkdir(exist_ok=True, parents=True)
    if args.launch:
        leaves = matched_burst(*args.launch[:2], pan=1)
        pines = matched_burst(*args.launch[2:], pan=4)
        name, duration = 'SpectralGI-v0.2-' + args.edition, 84
        title = 'SpectralGI v0.2 / ' + ('暮色之后' if args.edition == 'zh' else 'After dusk')
        frames = chain(showcase(args, args.edition), bridge(args), walkthrough(args, decode),
                       forest(args, leaves, pines))
    else:
        name = 'SpectralGI-' + ('Explained-'+args.edition if tech else 'After-Dusk')
        duration = 44 if tech else 32
        title = 'SpectralGI / ' + ('How light travels' if tech else 'After dusk')
        frames = walkthrough(args, decode) if tech else showcase(args)
    base = args.out / (name + '.mp4')
    score(base.with_suffix('.wav'), duration, tech, launch=bool(args.launch))
    partial = base.with_suffix('.part.mp4')
    cmd = [args.ffmpeg, '-nostdin', '-y', '-v', 'error', '-f', 'rawvideo', '-pix_fmt', 'rgb24',
           '-s', '%dx%d' % args.size, '-r', '24', '-i', '-', '-i', str(base.with_suffix('.wav')),
           '-vf', 'scale=in_range=pc:out_range=tv:out_color_matrix=bt709,format=yuv420p,'
                  'setparams=range=tv:color_primaries=bt709:color_trc=bt709:colorspace=bt709',
           '-colorspace', 'bt709', '-color_primaries', 'bt709', '-color_trc', 'bt709',
           '-c:v', 'libx264', '-threads', '8', '-preset', 'medium' if args.launch else 'fast',
           '-crf', str(args.crf), '-movflags', '+faststart',
           '-c:a', 'aac', '-b:a', '320k' if args.launch else '256k',
           '-af', 'loudnorm=I=-16:TP=-2:LRA=10,aresample=48000', '-metadata', 'title='+title]
    if args.launch:
        cmd += ['-g', '48', '-force_key_frames', '0,2,6.5,10,15,21,25,29,32,38,44,50,55,62,67,73,77,81']
    cmd.append(str(partial))
    with subprocess.Popen(cmd, stdin=subprocess.PIPE) as writer:
        for n, frame in enumerate(frames, 1):
            if not args.launch and n == (96 if tech else 111):
                frame.resize((1600, 900), Image.Resampling.LANCZOS).save(base.with_suffix('.webp'), quality=92)
            if n % 120 == 0:
                print(f'{name}: {n}/{duration*24}', flush=True)
            writer.stdin.write(frame.tobytes())
        if n != duration*24 - 72:
            raise ValueError(f'Unexpected cut length: {n}')
        for frame in end_card(args.size, args.edition, launch=bool(args.launch)):
            writer.stdin.write(frame.tobytes())
        writer.stdin.close()
        if writer.wait():
            raise RuntimeError('FFmpeg encode failed')
    partial.replace(base)
    if args.web:
        web_copy(base, args.web, args.ffmpeg)


if __name__ == '__main__':
    main()
