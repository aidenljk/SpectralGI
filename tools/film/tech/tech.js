/* 'How Light Travels': the engine of the walkthrough film. Every frame is drawn on a canvas from the film time alone
   (film.draw(seconds)), so a browser can render the film frame by frame (capture.cjs). Scenes are in scenes.js, the
   narration in script.json; drawing uses a 1920 x 1080 coordinate system whatever the output size. */
'use strict';
const Q = new URLSearchParams(location.search);
const W = +Q.get('w') || 1920, H = Math.round(W * 9 / 16), S = W / 1920;
const LANG = Q.get('lang') === 'en' ? 'en' : 'zh';
const SUBS = Q.get('subs') !== '0';
const L = (zh, en) => LANG === 'zh' ? zh : en;
const cv = document.getElementById('c');
cv.width = W; cv.height = H; cv.style.width = W + 'px'; cv.style.height = H + 'px';
const g = cv.getContext('2d', { alpha: false });

const C = { ink: '#06080b', ground: '#0a0d12', raise: '#10141b', text: '#f3f0ea', soft: '#d6d5d0', mute: '#9aa0aa', faint: '#666d78',
            b: '#4d74ff', gr: '#21CE78', a: '#FFB01F', r: '#FF4733', sky: '#8db8ff', sun: '#fff1cf' };
const WAVES = [C.b, C.gr, C.a, C.r];
const SPECTRUM = ['#5b4bff', '#3E64FF', '#22b8e6', '#21CE78', '#c9d92a', '#FFB01F', '#ff7a2a', '#FF4733'];

/* ---------- time ---------- */
const clamp = (x, a = 0, b = 1) => Math.min(b, Math.max(a, x));
const lerp = (a, b, u) => a + (b - a) * u;
const seg = (t, a, b) => clamp((t - a) / (b - a));
const ease = u => u * u * (3 - 2 * u);
const eo = u => 1 - Math.pow(1 - u, 3);
const eio = u => u < .5 ? 4 * u * u * u : 1 - Math.pow(-2 * u + 2, 3) / 2;
/** 0 before a, 1 between, 0 after b: in over d, out over d2. */
const io = (t, a, b, d = .6, d2 = .5) => ease(seg(t, a, a + d)) * (1 - ease(seg(t, b - d2, b)));
/** A value that is 0 before a and eases to 1 over d. */
const up = (t, a, d = .6) => eo(seg(t, a, a + d));
/** Piecewise linear map through the points [[x, y], ...] (x ascending): a scene's seconds -> its design seconds. */
const warp = pts => x => {
  if (x <= pts[0][0]) return pts[0][1] + (x - pts[0][0]);
  for (let i = 1; i < pts.length; i++) if (x <= pts[i][0]) return lerp(pts[i - 1][1], pts[i][1], (x - pts[i - 1][0]) / (pts[i][0] - pts[i - 1][0]));
  return pts[pts.length - 1][1] + (x - pts[pts.length - 1][0]);
};
/** Deterministic pseudo-random number in 0..1 from an integer. */
const rnd = n => { let x = Math.imul(n ^ 0x9e3779b9, 0x85ebca6b); x ^= x >>> 13; x = Math.imul(x, 0xc2b2ae35); x ^= x >>> 16; return (x >>> 0) / 4294967296; };

/* ---------- drawing ---------- */
function txt(s, x, y, o = {}) {
  const size = o.size || 28;
  if (s.includes(' × ')) return times(s, x, y, o);
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.font = `${o.weight || 400} ${size}px Archivo, "Noto Sans SC", sans-serif`;
  g.fontStretch = o.stretch || 'normal';
  const track = (o.track ?? 0) * size;
  g.letterSpacing = track + 'px';
  g.textAlign = o.align || 'left';
  g.textBaseline = o.base || 'alphabetic';
  g.fillStyle = o.color || C.text;
  if (o.shadow) { g.shadowColor = 'rgba(0,0,0,.85)'; g.shadowBlur = 14; }
  if (o.glow) { g.shadowColor = o.glow; g.shadowBlur = o.blur || 22; }
  // letter spacing also follows the last letter: centre and right alignment take it back
  g.fillText(s, x + (g.textAlign === 'center' ? track / 2 : g.textAlign === 'right' ? track : 0), y);
  g.restore();
}
/** "2560 × 1440": the multiplication sign is drawn (Archivo's own fills in as a blot at light weights). */
function times(s, x, y, o) {
  const size = o.size || 28, parts = s.split(' × '), gap = .3 * size, cross = .4 * size;
  const widths = parts.map(p => width(p, o)), total = widths.reduce((a, b) => a + b, 0) + (parts.length - 1) * (2 * gap + cross);
  let at = x - (o.align === 'center' ? total / 2 : o.align === 'right' ? total : 0);
  parts.forEach((p, i) => {
    txt(p, at, y, { ...o, align: 'left' });
    at += widths[i] - (o.track ?? 0) * size;        // the spacing after the last letter is not part of the word
    if (i + 1 < parts.length) {
      const cx = at + gap + cross / 2, cy = y - .34 * size, h = cross / 2, w = Math.max(1.5, size * (o.weight || 400) / 400 * .07);
      stroke([[cx - h, cy - h], [cx + h, cy + h]], { color: o.color || C.text, width: w, alpha: o.alpha, cap: 'butt' });
      stroke([[cx - h, cy + h], [cx + h, cy - h]], { color: o.color || C.text, width: w, alpha: o.alpha, cap: 'butt' });
      at += 2 * gap + cross;
    }
  });
}
function width(s, o = {}) {
  const size = o.size || 28;
  g.save();
  g.font = `${o.weight || 400} ${size}px Archivo, "Noto Sans SC", sans-serif`;
  g.fontStretch = o.stretch || 'normal';
  g.letterSpacing = ((o.track ?? 0) * size) + 'px';
  const w = g.measureText(s).width;
  g.restore();
  return w;
}
/** Small capitals label. */
const label = (s, x, y, o = {}) => txt(LANG === 'zh' ? s : s.toUpperCase(), x, y, { size: L(22, 18), weight: 500, track: L(.2, .2), color: C.mute, ...o });

function stroke(p, o = {}) {
  if (p.length < 2) return;
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.strokeStyle = o.color || C.text; g.lineWidth = o.width || 2; g.lineCap = o.cap || 'round'; g.lineJoin = 'round';
  if (o.dash) g.setLineDash(o.dash);
  if (o.glow) { g.shadowColor = o.glow === true ? (o.color || C.text) : o.glow; g.shadowBlur = o.blur || 16; }
  g.beginPath(); g.moveTo(p[0][0], p[0][1]);
  for (let i = 1; i < p.length; i++) g.lineTo(p[i][0], p[i][1]);
  g.stroke();
  g.restore();
}
function partial(p, u) {
  let total = 0;
  for (let i = 1; i < p.length; i++) total += Math.hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1]);
  const want = total * clamp(u), out = [p[0]];
  let acc = 0;
  for (let i = 1; i < p.length; i++) {
    const d = Math.hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1]);
    if (acc + d >= want) { const k = d ? (want - acc) / d : 0; out.push([lerp(p[i - 1][0], p[i][0], k), lerp(p[i - 1][1], p[i][1], k)]); return out; }
    out.push(p[i]); acc += d;
  }
  return out;
}
function dot(x, y, r, o = {}) {
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.fillStyle = o.color || C.text;
  if (o.glow) { g.shadowColor = o.glow === true ? (o.color || C.text) : o.glow; g.shadowBlur = o.blur || 18; }
  g.beginPath(); g.arc(x, y, r, 0, 7); g.fill();
  g.restore();
}
function ring(x, y, r, o = {}) {
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.strokeStyle = o.color || C.text; g.lineWidth = o.width || 2;
  g.beginPath(); g.arc(x, y, r, 0, 7); g.stroke();
  g.restore();
}
/** A light ray: the part of the polyline travelled at u (0..1), with a glow and a bright head while it moves. */
function ray(p, u, o = {}) {
  if (u <= 0) return;
  const q = partial(p, u);
  stroke(q, { ...o, width: (o.width || 3) * 2.4, alpha: (o.alpha ?? 1) * .22, glow: true, blur: 26 });
  stroke(q, { ...o, width: o.width || 3, glow: true, blur: 10 });
  if (u < 1) { const e = q[q.length - 1]; dot(e[0], e[1], (o.width || 3) * 1.5, { color: '#fff', glow: o.color || '#fff', alpha: o.alpha }); }
}
function box(x, y, w, h, o = {}) {
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.beginPath(); g.roundRect(x, y, w, h, o.r || 0);
  if (o.fill) { g.fillStyle = o.fill; g.fill(); }
  if (o.stroke) { g.strokeStyle = o.stroke; g.lineWidth = o.width || 1.5; g.stroke(); }
  g.restore();
}
/** A raised panel like the site's cards. */
const panel = (x, y, w, h, a = 1) => box(x, y, w, h, { r: 18, fill: 'rgba(12,16,22,.86)', stroke: 'rgba(255,255,255,.12)', alpha: a });
function spectrumLine(x, y, w, h = 2, a = 1) {
  if (w <= 0 || a <= 0) return;
  const grad = g.createLinearGradient(x, 0, x + w, 0);
  SPECTRUM.forEach((c, i) => grad.addColorStop(i / (SPECTRUM.length - 1), c));
  g.save(); g.globalAlpha *= a; g.fillStyle = grad; g.fillRect(x, y, w, h); g.restore();
}
function shade(a, color = C.ink) { if (a > 0) { g.save(); g.globalAlpha = clamp(a); g.fillStyle = color; g.fillRect(0, 0, 1920, 1080); g.restore(); } }

/* ---------- colour of a wavelength (nm), the way spectra are usually drawn (after Bruton) ---------- */
function wave(l, gain = 1) {
  let r = 0, gg = 0, b = 0;
  if (l < 440) { r = (440 - l) / 60; b = 1; }
  else if (l < 490) { gg = (l - 440) / 50; b = 1; }
  else if (l < 510) { gg = 1; b = (510 - l) / 20; }
  else if (l < 580) { r = (l - 510) / 70; gg = 1; }
  else if (l < 645) { r = 1; gg = (645 - l) / 65; }
  else r = 1;
  const f = (l < 420 ? .35 + .65 * (l - 380) / 40 : l > 700 ? .35 + .65 * (780 - l) / 80 : 1) * gain;
  const enc = v => Math.round(255 * Math.pow(clamp(v * f), .8));
  return `rgb(${enc(r)},${enc(gg)},${enc(b)})`;
}

/* ---------- images ---------- */
const IMG = {};
async function load(name, url) {
  try {
    const r = await fetch(url);
    if (!r.ok) throw new Error(r.status);
    IMG[name] = await createImageBitmap(await r.blob());
  } catch (e) { IMG[name] = null; }
}
/** The image covering the rectangle (o.zoom, o.cx, o.cy: which part; o.nearest: blocky pixels). */
function image(name, x, y, w, h, o = {}) {
  const im = IMG[name];
  g.save();
  g.globalAlpha *= o.alpha ?? 1;
  g.beginPath(); g.roundRect(x, y, w, h, o.r || 0); g.clip();
  if (!im) {
    g.fillStyle = '#141a22'; g.fillRect(x, y, w, h);
    txt(name, x + w / 2, y + h / 2, { align: 'center', color: C.faint, size: 22 });
  } else {
    const s = Math.max(w / im.width, h / im.height) * (o.zoom || 1), dw = im.width * s, dh = im.height * s;
    const dx = Math.min(x, Math.max(x + w - dw, x + w / 2 - (o.cx ?? .5) * dw)), dy = Math.min(y, Math.max(y + h - dh, y + h / 2 - (o.cy ?? .5) * dh));
    g.imageSmoothingEnabled = !o.nearest; g.imageSmoothingQuality = 'high';
    g.drawImage(im, dx, dy, dw, dh);
  }
  g.restore();
}
/** Frame n of a footage sequence (assets/<seq>/NNNN.jpg), loaded when asked for. */
const footage = {};
async function frame(seq, n) {
  const f = footage[seq] || (footage[seq] = { n: -1 });
  if (f.n === n) return;
  f.n = n;
  if (IMG[seq]) IMG[seq].close?.();
  await load(seq, `/assets/${seq}/${String(n).padStart(4, '0')}.jpg`);
}

/* ---------- chrome: chapter, progress, subtitles ---------- */
let SCRIPT = { duration: 181, chapters: [], lines: [] }, DATA = {};
function chrome(T) {
  const first = SCRIPT.chapters[1]?.at ?? 0, end = SCENES[SCENES.length - 1].t0;
  if (T >= first && T < end) {
    let i = 0;
    while (i + 1 < SCRIPT.chapters.length && T >= SCRIPT.chapters[i + 1].at) i++;
    const ch = SCRIPT.chapters[i], next = SCRIPT.chapters[i + 1]?.at ?? end, a = io(T, ch.at + .35, next - .05, .7, .45);
    spectrumLine(120, 93, 44, 2, a);
    txt(String(i).padStart(2, '0'), 184, 101, { size: 20, weight: 600, color: C.mute, track: .14, alpha: a, shadow: true });
    txt(L(ch.zh, ch.en.toUpperCase()), 232, 101, { size: L(24, 20), weight: 500, track: L(.32, .24), alpha: a, shadow: true });
    txt('SpectralGI', 1800, 101, { align: 'right', size: 20, weight: 700, stretch: 'expanded', color: C.soft, alpha: .8 * a, shadow: true });
  }
  g.save(); g.globalAlpha = .1; g.fillStyle = '#fff'; g.fillRect(0, 1076, 1920, 2); g.restore();
  spectrumLine(0, 1076, 1920 * clamp(T / SCRIPT.duration), 2, .8);
}
function wrap(s, max, o) {
  if (width(s, o) <= max) return [s];
  if (/\s/.test(s) && LANG === 'en') {
    const words = s.split(' '), rows = [''];
    for (const w of words) {
      const t = rows[rows.length - 1] ? rows[rows.length - 1] + ' ' + w : w;
      if (width(t, o) > max * .62 && rows.length === 1 && rows[0]) rows.push(w); else rows[rows.length - 1] = t;
    }
    return rows;
  }
  let best = -1;
  for (let i = 1; i < s.length - 1; i++) if ('，、：；。？'.includes(s[i]) && (best < 0 || Math.abs(i - s.length / 2) < Math.abs(best - s.length / 2))) best = i;
  return best < 0 ? [s] : [s.slice(0, best + 1), s.slice(best + 1)];
}
function subtitles(T) {
  const scrim = g.createLinearGradient(0, 850, 0, 1080);
  scrim.addColorStop(0, 'rgba(6,8,11,0)'); scrim.addColorStop(.75, 'rgba(6,8,11,.78)'); scrim.addColorStop(1, 'rgba(6,8,11,.9)');
  g.fillStyle = scrim; g.fillRect(0, 850, 1920, 230);
  if (!SUBS) return;
  for (const line of SCRIPT.lines) {
    const a = ease(seg(T, line.t[0] - .2, line.t[0] + .2)) * (1 - ease(seg(T, line.t[1], line.t[1] + .3)));
    if (a <= 0) continue;
    const o = { size: L(38, 33), weight: 400, track: L(.07, .005) };
    const rows = wrap(line[LANG], 1560, o);
    rows.forEach((r, i) => txt(r, 960, 1012 - (rows.length - 1 - i) * o.size * 1.5, { ...o, align: 'center', alpha: a, shadow: true }));
  }
}

/* ---------- the film ---------- */
const SCENES = [];
/** scene(start, end, draw(t, T), pre(t)): t counts from the scene's start; pre may load footage frames. */
const scene = (t0, t1, draw, pre) => SCENES.push({ t0, t1, draw, pre });
async function draw(T) {
  g.setTransform(1, 0, 0, 1, 0, 0);
  g.globalAlpha = 1;
  g.fillStyle = C.ink; g.fillRect(0, 0, W, H);
  g.setTransform(S, 0, 0, S, 0, 0);
  // the ground of every scene: a soft pool of light
  const pool = g.createRadialGradient(960, 480, 80, 960, 480, 1150);
  pool.addColorStop(0, '#0e131b'); pool.addColorStop(1, C.ink);
  g.fillStyle = pool; g.fillRect(0, 0, 1920, 1080);
  for (const s of SCENES) {
    if (T < s.t0 || T >= s.t1) continue;
    if (s.pre) await s.pre(T - s.t0, T);
    g.save();
    s.draw(T - s.t0, T);
    g.restore();
    shade(1 - io(T, s.t0, s.t1, .55, .55));
  }
  subtitles(T);
  chrome(T);
}
window.film = {
  fps: 24,
  get duration() { return SCRIPT.duration; },
  draw,
  ready: (async () => {
    const get = async (url, fallback) => { try { const r = await fetch(url); return r.ok ? await r.json() : fallback; } catch (e) { return fallback; } };
    SCRIPT = await get('/script.json', SCRIPT);
    DATA = await get('/assets/data.json', {});
    await Promise.all([...Object.entries(window.STILLS || {}).map(([name, url]) => load(name, url)), document.fonts.load('400 30px Archivo'),
      document.fonts.load('300 30px Archivo'), document.fonts.load('700 30px Archivo'), document.fonts.load('400 30px "Noto Sans SC"', '光'),
      document.fonts.load('300 30px "Noto Sans SC"', '光'), document.fonts.load('500 30px "Noto Sans SC"', '光')]);
    await document.fonts.ready;
    if (DATA.tiles) window.TILES = DATA.tiles;
    return true;
  })(),
};
