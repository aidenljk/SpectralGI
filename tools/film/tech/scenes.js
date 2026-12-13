/* 'How Light Travels': the scenes. Times in the scene() calls are film seconds and follow script.json; inside a
   scene t counts from its start, on the clock the animation was designed on: warp() stretches that clock to the
   sentence times of script.json (new seconds -> design seconds), so the narration can be re-paced without touching
   the animation. Diagrams are schematic (dispersion is exaggerated and says so); every image, tile
   map and number comes from a render or a measurement (tech.py collects them into assets/). */
'use strict';
window.STILLS = {
  conv1: '/assets/conv/1.png', conv4: '/assets/conv/4.png', conv16: '/assets/conv/16.png', conv64: '/assets/conv/64.png',
  conv256: '/assets/conv/256.png', conv1024: '/assets/conv/1024.png',
  kelp: '/assets/kelp.jpg',
  reconOff: '/assets/recon/off.png',
  adFinal: '/assets/adaptive/final.png',
  reefControl: '/assets/reef-control.png', reefBeam: '/assets/reef-beam.png',
};

/* ---------- blocks of the diagrams ---------- */
function block(x, y, s, fill, top) {
  g.fillStyle = fill; g.fillRect(x, y, s, s);
  if (top) { g.fillStyle = top; g.fillRect(x, y, s, s * .2); }
  g.strokeStyle = 'rgba(255,255,255,.07)'; g.lineWidth = 1; g.strokeRect(x + .5, y + .5, s - 1, s - 1);
}
function leafBlock(x, y, s, seed) {
  block(x, y, s, '#20372a');
  for (let j = 0; j < 4; j++) for (let i = 0; i < 4; i++) {
    const r = rnd(seed * 31 + j * 4 + i);
    if (r > .5) { g.fillStyle = r > .8 ? 'rgba(130,200,130,.2)' : 'rgba(0,0,0,.28)'; g.fillRect(x + i * s / 4, y + j * s / 4, s / 4, s / 4); }
  }
}
function cameraIcon(x, y, a = 1) {      // lens at (x, y), looking right
  g.save(); g.globalAlpha *= a;
  box(x - 104, y - 34, 92, 68, { r: 10, fill: '#161b23', stroke: 'rgba(255,255,255,.42)', width: 2 });
  g.beginPath(); g.moveTo(x - 12, y - 14); g.lineTo(x + 12, y - 28); g.lineTo(x + 12, y + 28); g.lineTo(x - 12, y + 14); g.closePath();
  g.fillStyle = '#161b23'; g.fill(); g.strokeStyle = 'rgba(255,255,255,.42)'; g.lineWidth = 2; g.stroke();
  dot(x - 58, y, 13, { color: 'rgba(255,255,255,.12)' }); ring(x - 58, y, 13, { color: 'rgba(255,255,255,.42)', width: 2 });
  g.restore();
}
/** A ring that grows and fades where a path arrives (at time t0). */
function pulse(x, y, t, t0, color) {
  const u = seg(t, t0, t0 + .7);
  if (u > 0 && u < 1) ring(x, y, 10 + 46 * eo(u), { color, width: 3, alpha: 1 - u });
}

/* ================= 0 · title ================= */
scene(0, 9, t => {
  const y = 660;
  ray([[240, y], [960, y]], eo(seg(t, .5, 2.1)), { color: '#ffffff', width: 3 });
  const fan = eo(seg(t, 2.0, 3.8));
  WAVES.forEach((c, i) => { const a = (i - 1.5) * .045; ray([[960, y], [960 + 760 * Math.cos(a), y + 760 * Math.sin(a)]], fan, { color: c, width: 3 }); });
  stroke([[960, y - 30], [960, y + 30]], { color: C.text, alpha: .55 * ease(seg(t, 1.6, 2.2)), width: 1.5 });
  const a = io(t, 2.7, 9, 1.3, .8), rise = 14 * (1 - eo(seg(t, 2.7, 4.2)));
  txt(L('光如何传播', 'How Light Travels'), 960, 452 + rise, { align: 'center', size: L(136, 124), weight: 300, track: L(.3, -.012), stretch: L('normal', 'semi-expanded'), alpha: a });
  txt(L('HOW LIGHT TRAVELS', 'A TECHNICAL WALKTHROUGH'), 960, 536 + rise, { align: 'center', size: 23, weight: 500, track: .52, stretch: 'expanded', color: C.soft, alpha: a * .9 });
  txt('SpectralGI v0.2', 960, 806, { align: 'center', size: 20, weight: 650, track: .14, stretch: 'expanded', color: C.mute, alpha: io(t, 3.6, 9, 1, .8) });
});

/* ================= 1 · light paths ================= */
const PIN = [300, 640];
const PATHS = [   // px: the pixel the path belongs to; at: start and end of each segment; fill: what the pixel receives
  { px: 5, pts: [PIN, [697, 780], [1730, 200]], at: [1.2, 2.2, 2.4, 3.6], color: '#ffe7b0', fill: '#c9dd7c', end: 'sun' },
  { px: 4, pts: [PIN, [1095, 780], [905, 724]], at: [5.4, 6.2, 7.0, 7.6], color: '#ffc566', fill: '#7d6c36', end: 'lamp', shadow: { pts: [[1095, 780], [1253, 636]], at: [6.3, 6.9] } },
  { px: 3, pts: [PIN, [1300, 640], [1180, 780], [905, 724]], at: [7.4, 8.1, 8.2, 8.7, 8.8, 9.3], color: '#ffc566', fill: '#5b4630', end: 'lamp' },
  { px: 2, pts: [PIN, [1920, 355]], at: [8.8, 9.6], color: C.sky, fill: '#7fa8ea', end: 'sky' },
  { px: 6, pts: [PIN, [565, 780], [1730, 200]], at: [9.2, 9.6, 9.7, 10.3], color: '#ffe7b0', fill: '#d2e486', end: 'sun' },
  { px: 1, pts: [PIN, [1920, 68]], at: [9.6, 10.3], color: C.sky, fill: '#8db4f2', end: 'sky' },
  { px: 0, pts: [PIN, [1510, 0]], at: [9.8, 10.4], color: C.sky, fill: '#96bcf6', end: 'sky' },
];
function world(a) {
  g.save(); g.globalAlpha *= a;
  const sun = g.createRadialGradient(1730, 200, 10, 1730, 200, 300);
  sun.addColorStop(0, 'rgba(255,236,190,.5)'); sun.addColorStop(.25, 'rgba(255,210,140,.14)'); sun.addColorStop(1, 'rgba(255,210,140,0)');
  g.fillStyle = sun; g.fillRect(1380, -120, 700, 700);
  dot(1730, 200, 44, { color: C.sun, glow: '#ffd88a', blur: 60 });
  for (let x = 520; x < 1920; x += 72) { block(x, 780, 72, '#26332a', '#4f8a45'); block(x, 852, 72, '#231d17'); block(x, 924, 72, '#1b1712'); block(x, 996, 72, '#15120e'); }
  block(1300, 636, 72, '#3a2d22'); block(1300, 708, 72, '#3a2d22');
  for (let j = 0; j < 2; j++) for (let i = 0; i < 3; i++) leafBlock(1228 + 72 * i, 492 + 72 * j, 72, j * 3 + i + 1);
  g.fillStyle = '#2a2e36'; g.fillRect(897, 744, 10, 36);
  const glow = g.createRadialGradient(902, 722, 4, 902, 722, 170);
  glow.addColorStop(0, 'rgba(255,176,31,.45)'); glow.addColorStop(1, 'rgba(255,176,31,0)');
  g.fillStyle = glow; g.fillRect(722, 542, 360, 360);
  box(884, 700, 36, 44, { r: 5, fill: '#ffcf70', stroke: '#3a3f49', width: 3 });
  cameraIcon(PIN[0], PIN[1]);
  label(L('相机', 'camera'), 242, 722, { align: 'center' });
  label(L('像素', 'pixels'), 470, 508, { align: 'center' });
  label(L('太阳', 'sun'), 1730, 296, { align: 'center' });
  label(L('灯', 'lamp'), 902, 680, { align: 'center' });
  g.restore();
}
const CONV = [1, 4, 16, 64, 256, 1024], CONV_AT = [11.6, 16.4, 17.9, 19.4, 20.9, 22.4];
const W1 = warp([[0, 0], [5.8, 5.4], [12.6, 11.4], [18.2, 16.4], [27, 25]]);
scene(9, 36, t => {
  t = W1(t);
  const dia = io(t, .3, 12.4, .9, 1.0);
  if (dia > 0) {
    world(dia);
    g.save(); g.globalAlpha *= dia;
    for (const p of PATHS) {
      const n = p.pts.length - 1, done = p.at[2 * n - 1], rest = lerp(1, .42, ease(seg(t, done + .5, done + 2)));
      for (let k = 0; k < n; k++) ray([p.pts[k], p.pts[k + 1]], seg(t, p.at[2 * k], p.at[2 * k + 1]), { color: k === 0 ? '#ffffff' : p.color, alpha: rest, width: 3 });
      for (let k = 1; k < n; k++) if (t >= p.at[2 * k - 1]) dot(p.pts[k][0], p.pts[k][1], 6, { color: '#fff', glow: p.color, alpha: rest });
      if (p.shadow) {        // the way to the sun is blocked by the leaves
        const u = seg(t, p.shadow.at[0], p.shadow.at[1]);
        if (u > 0) {
          stroke(partial(p.shadow.pts, u), { color: '#ffe7b0', dash: [10, 10], width: 2.5, alpha: .8 * rest });
          if (u >= 1) { const [x, y] = p.shadow.pts[1]; stroke([[x - 9, y - 9], [x + 9, y + 9]], { color: C.r, width: 3.5, alpha: rest }); stroke([[x - 9, y + 9], [x + 9, y - 9]], { color: C.r, width: 3.5, alpha: rest }); }
        }
      }
      const last = p.pts[n];
      if (p.end !== 'sky') pulse(last[0], last[1], t, done, p.color);
    }
    for (let i = 0; i < 7; i++) {         // the image: one column of pixels
      const p = PATHS.find(q => q.px === i), n = p.pts.length - 1, a = up(t, p.at[2 * n - 1] + .1, .5);
      box(455, 535 + 30 * i, 30, 30, { fill: p.fill, alpha: a });
      box(455, 535 + 30 * i, 30, 30, { stroke: 'rgba(255,255,255,.38)', width: 1.5 });
      if (a > 0 && a < 1) box(451, 531 + 30 * i, 38, 38, { stroke: '#fff', width: 2, alpha: 1 - a });
    }
    g.restore();
  }
  // the same thing in a render: more and more paths per pixel
  const real = ease(seg(t, 11.5, 12.6));
  if (real > 0) {
    const zoom = 1 + .05 * seg(t, 11.5, 25);
    CONV.forEach((n, i) => { const v = i ? ease(seg(t, CONV_AT[i], CONV_AT[i] + .55)) : real; if (v > 0) image('conv' + n, 0, 0, 1920, 1080, { alpha: v, zoom }); });
    const top = g.createLinearGradient(0, 0, 0, 280);        // keeps the chapter line readable over a bright render
    top.addColorStop(0, 'rgba(6,8,11,.78)'); top.addColorStop(1, 'rgba(6,8,11,0)');
    g.save(); g.globalAlpha = real; g.fillStyle = top; g.fillRect(0, 0, 1920, 280); g.restore();
    let k = 0;
    while (k + 1 < CONV.length && t >= CONV_AT[k + 1] + .28) k++;
    const a = real * (1 - ease(seg(t, 24.2, 24.8)));
    panel(1436, 150, 364, 168, a);
    txt(CONV[k].toLocaleString('en-US'), 1472, 244, { size: 84, weight: 300, alpha: a, stretch: 'semi-expanded' });
    label(L('条光路 / 像素', CONV[k] === 1 ? 'path per pixel' : 'paths per pixel'), 1474, 288, { alpha: a, color: C.soft });
    label(L('离线路径追踪 · 未降噪的原始画面', 'offline path tracing · raw, no denoiser'), 120, 150, { alpha: a, shadow: true, color: C.soft });
  }
});

/* ================= 2 · real time ================= */
function restirPanel(t, a) {
  panel(1160, 190, 640, 300, a);
  g.save(); g.globalAlpha *= a;
  txt('ReSTIR', 1200, 250, { size: 34, weight: 650, stretch: 'semi-expanded' });
  txt(L('复用光源样本', 'reuses light samples'), 1200, 300, { size: L(26, 24), color: C.soft, track: L(.06, 0) });
  label(L('相邻像素 · 上一帧', 'neighbours · last frame'), 1200, 444);
  const ox = 1480, oy = 228, c = 36, cols = 8, rows = 6, centre = [4, 3];
  const cell = (i, j, dx = 0, dy = 0) => [ox + dx + i * c + c / 2, oy + dy + j * c + c / 2];
  for (let j = 0; j < rows; j++) for (let i = 0; i < cols; i++) box(ox - 14 + i * c, oy + 12 + j * c, c - 3, c - 3, { r: 3, stroke: 'rgba(120,150,255,.22)', width: 1 });   // last frame
  for (let j = 0; j < rows; j++) for (let i = 0; i < cols; i++) box(ox + i * c, oy + j * c, c - 3, c - 3, { r: 3, fill: 'rgba(255,255,255,.035)', stroke: 'rgba(255,255,255,.2)', width: 1 });
  const [cx, cy] = cell(...centre);
  [[1, 1], [6, 0], [2, 5], [7, 4], [3, 1], [6, 3]].forEach((n, k) => {
    const [x, y] = cell(...n), u = (t * .62 + k * .19) % 1, v = eio(clamp(u * 1.5));
    box(x - c / 2, y - c / 2, c - 3, c - 3, { r: 3, fill: 'rgba(255,176,31,.16)' });
    stroke([[x, y], [cx, cy]], { color: C.a, alpha: .22, width: 1.5 });
    dot(lerp(x, cx, v), lerp(y, cy, v), 4.5, { color: C.a, glow: true, alpha: u < .7 ? 1 : 1 - (u - .7) / .3 });
  });
  const [px, py] = cell(centre[0], centre[1], -14, 12), u = (t * .62 + .5) % 1, v = eio(clamp(u * 1.5));
  dot(lerp(px, cx, v), lerp(py, cy, v), 4.5, { color: C.b, glow: true, alpha: u < .7 ? 1 : 1 - (u - .7) / .3 });
  box(cx - c / 2, cy - c / 2, c - 3, c - 3, { r: 3, fill: 'rgba(255,255,255,.2)', stroke: '#fff', width: 2 });
  g.restore();
}
function cachePanel(t, a) {
  panel(1160, 514, 640, 286, a);
  g.save(); g.globalAlpha *= a;
  txt(L('神经辐射缓存', 'Neural radiance cache'), 1200, 574, { size: L(32, 30), weight: L(500, 650), stretch: L('normal', 'semi-expanded'), track: L(.06, 0) });
  txt(L('余下的光在这里查询', 'the rest of the light is looked up here'), 1200, 622, { size: L(26, 24), color: C.soft, track: L(.06, 0) });
  label(L('光路提前结束', 'the path ends early'), 1200, 756);
  const p = [[1470, 746], [1560, 668], [1648, 744]], u = (t * .4) % 1;
  stroke([p[2], [1722, 676], [1772, 738]], { color: C.text, dash: [6, 9], alpha: .28, width: 2 });
  ray([p[0], p[1]], seg(u, .05, .3), { color: '#fff', width: 2.5 });
  ray([p[1], p[2]], seg(u, .32, .55), { color: '#fff', width: 2.5 });
  dot(p[0][0], p[0][1], 6, { color: '#fff' }); dot(p[1][0], p[1][1], 5, { color: '#fff', alpha: u > .3 ? 1 : .3 });
  const hit = ease(seg(u, .55, .7)) * (1 - ease(seg(u, .9, 1)));
  box(p[2][0] - 16, p[2][1] - 16, 32, 32, { r: 7, fill: `rgba(33,206,120,${.25 + .6 * hit})`, stroke: C.gr, width: 2 });
  if (hit > 0) ring(p[2][0], p[2][1], 22 + 22 * hit, { color: C.gr, alpha: .7 * (1 - hit) + .1, width: 2 });
  g.restore();
}
const W2 = warp([[0, 0], [7.0, 6.0], [14.2, 12.0], [20.4, 17.4], [30, 24]]);
scene(36, 66, t => {
  t = W2(t);
  const wipe = eio(seg(t, 12.3, 16.6));
  if (wipe < 1) image('rt-raw', 0, 0, 1920, 1080);
  if (wipe > 0) { g.save(); g.beginPath(); g.rect(0, 0, 1920 * wipe, 1080); g.clip(); image('rt-rr', 0, 0, 1920, 1080); g.restore(); }
  shade(.55 * io(t, 5.7, 12.1, .7, .7));
  const top = g.createLinearGradient(0, 0, 0, 260);        // keeps the chapter line readable over footage
  top.addColorStop(0, 'rgba(6,8,11,.7)'); top.addColorStop(1, 'rgba(6,8,11,0)');
  g.fillStyle = top; g.fillRect(0, 0, 1920, 260);
  const panels = io(t, 5.9, 12.0, .7, .6);
  if (panels > 0) { restirPanel(t, panels); cachePanel(t, panels); }
  if (wipe > 0 && wipe < 1) stroke([[1920 * wipe, 0], [1920 * wipe, 1080]], { color: '#fff', width: 2.5, glow: true });
  const raw = io(t, .7, 15.2, .6, .6), rr = up(t, 13.6) * (1 - ease(seg(t, 17.6, 18.2)));
  label(L('原始画面 · 每像素 1 条光路', 'raw frame · 1 path per pixel'), 1800, 820, { align: 'right', alpha: raw * (wipe < .8 ? 1 : 0), color: C.text, shadow: true });
  label(L('DLSS 光线重建', 'DLSS Ray Reconstruction'), 120, 820, { alpha: rr, color: C.text, shadow: true });
  const stats = [['2560 × 1440', L('输出分辨率', 'output')], ['12', L('次反弹', 'bounces')], ['14–37 ms', L('每帧 GPU 耗时', 'GPU time per frame')], ['RTX 5060', L('笔记本 GPU · 8 GB', 'Laptop GPU · 8 GB')]];
  const band = up(t, 17.4, .8) * (1 - ease(seg(t, 23.4, 24)));
  if (band > 0) {
    const s = g.createLinearGradient(0, 560, 0, 900);
    s.addColorStop(0, 'rgba(6,8,11,0)'); s.addColorStop(1, 'rgba(6,8,11,.62)');
    g.save(); g.globalAlpha = band; g.fillStyle = s; g.fillRect(0, 560, 1920, 340); g.restore();
    stats.forEach(([v, l], i) => {
      const a = up(t, 17.6 + .22 * i, .7) * band, x = 120 + 440 * i, dy = 16 * (1 - up(t, 17.6 + .22 * i, .7));
      txt(v, x, 770 + dy, { size: 62, weight: 300, stretch: 'semi-expanded', alpha: a, shadow: true });
      label(l, x + 2, 814 + dy, { alpha: a, color: C.soft, shadow: true });
    });
  }
}, async t => {
  const n = clamp(Math.floor(t * 24), 0, (DATA.rt?.frames || 720) - 1), u = W2(t);       // the footage plays at its own speed
  if (u < 16.8) await frame('rt-raw', n);
  if (u > 12.1) await frame('rt-rr', n);
});

/* ================= 3 · spectral ================= */
const X0 = 260, X1 = 1660, NM0 = 380, NM1 = 730;
const nmX = l => X0 + (X1 - X0) * (l - NM0) / (NM1 - NM0);
function spectrumBand(y, h, a) {
  g.save(); g.globalAlpha *= a;
  g.beginPath(); g.roundRect(X0, y, X1 - X0, h, 8); g.clip();
  for (let x = X0; x < X1; x += 2) { g.fillStyle = wave(NM0 + (NM1 - NM0) * (x - X0) / (X1 - X0)); g.fillRect(x, y, 2.6, h); }
  g.restore();
  for (let l = 400; l <= 700; l += 50) {
    stroke([[nmX(l), y + h + 8], [nmX(l), y + h + 18]], { color: C.mute, width: 1.5, alpha: a });
    txt(l + ' nm', nmX(l), y + h + 44, { align: 'center', size: 18, color: C.mute, alpha: a, weight: 500, track: .06 });
  }
}
/** The four wavelengths of a path: the hero and three more, a quarter of the range apart. */
const heroes = u => [0, 1, 2, 3].map(j => NM0 + ((u + j / 4) % 1) * (NM1 - NM0)).sort((a, b) => a - b);
const N_OF = { glass: l => 1.5046 + 4200 / (l * l), water: l => 1.3242 + 3046 / (l * l), ice: l => 1.3009 + 2900 / (l * l) };
const ABSORB = [[450, .00922], [520, .0409], [590, .1351], [650, .340]];     // pure water, 1/m
const W3 = warp([[0, 0], [6.4, 6.0], [11.6, 10.8], [18.2, 17.0], [25, 23]]);
scene(66, 91, t => {
  t = W3(t);
  const kelp = ease(seg(t, 16.6, 18.0));
  const top = io(t, .4, 17.2, .8, .8);
  // red, green and blue give way to the spectrum
  const rgb = (1 - ease(seg(t, 2.6, 4.2))) * top, cont = ease(seg(t, 2.8, 4.4)) * top;
  [['B', '#3f6bff'], ['G', '#35c46a'], ['R', '#ff4a3d']].forEach(([n, c], i) => {
    const w = (X1 - X0) / 3;
    box(X0 + i * w + 6, 250, w - 12, 64, { r: 8, fill: c, alpha: rgb });
    txt(n, X0 + i * w + w / 2, 296, { align: 'center', size: 34, weight: 650, color: '#06080b', alpha: rgb });
  });
  if (cont > 0) spectrumBand(250, 64, cont);
  label(L('三个数字', 'three numbers'), X0, 222, { alpha: rgb });
  label(L('连续的光谱 · 380–730 nm', 'a continuous spectrum · 380–730 nm'), X0, 222, { alpha: cont });
  // every path draws its four wavelengths anew
  const hop = Math.floor((t - 5.4) / .95), into = (t - 5.4) / .95 - hop;
  const four = io(t, 5.4, 16.9, .6, .6);
  if (four > 0) {
    const fixed = ease(seg(t, 10.6, 11.4));           // then they settle for the refraction diagram
    const a = heroes(rnd(hop + 40)), b = heroes(rnd(hop + 41)), m = eio(seg(into, 0, .4));
    const ls = a.map((l, j) => lerp(lerp(l, b[j], m), [450, 520, 590, 650][j], fixed));
    ls.forEach(l => {
      const x = nmX(l);
      stroke([[x, 236], [x, 328]], { color: '#fff', width: 3, alpha: four, glow: wave(l) });
      g.save(); g.globalAlpha = four; g.fillStyle = '#fff'; g.beginPath(); g.moveTo(x - 9, 226); g.lineTo(x + 9, 226); g.lineTo(x, 238); g.closePath(); g.fill(); g.restore();
    });
    const bundle = io(t, 5.6, 10.8, .5, .5);
    if (bundle > 0) {
      const path = [[300, 640], [730, 520], [1180, 660], [1620, 540]], u = fixed > 0 ? 1 : eo(seg(into, .05, .8));
      ls.forEach((l, j) => ray(path.map(([x, y]) => [x, y + (j - 1.5) * 11]), u, { color: wave(l, 1.15), width: 3, alpha: bundle }));
      txt(L('一条光路 · 四个波长', 'one path · four wavelengths'), 960, 780, { align: 'center', size: L(34, 32), weight: 400, alpha: bundle, track: L(.12, .02) });
      ls.forEach((l, j) => txt(Math.round(l) + ' nm', 960 + (j - 1.5) * 170, 832, { align: 'center', size: 22, weight: 500, color: wave(l, 1.2), alpha: bundle }));
    }
  }
  // refraction: each wavelength has its own index
  const refr = io(t, 10.9, 17.0, .8, .7);
  if (refr > 0) {
    g.save(); g.globalAlpha *= refr;
    const water = g.createLinearGradient(0, 540, 0, 850);
    water.addColorStop(0, 'rgba(50,120,220,.26)'); water.addColorStop(1, 'rgba(20,60,130,.1)');
    g.fillStyle = water; g.fillRect(380, 540, 960, 310);
    stroke([[380, 540], [1340, 540]], { color: 'rgba(170,215,255,.8)', width: 2.5 });
    stroke([[860, 430], [860, 660]], { color: C.mute, dash: [6, 8], width: 1.5, alpha: .7 });
    label(L('空气', 'air'), 404, 516); label(L('水', 'water'), 404, 586);
    const u1 = seg(t, 11.5, 12.5), u2 = eo(seg(t, 12.5, 13.9));
    [0, 1, 2, 3].forEach(j => ray([[520 + j * 5, 370 - j * 2.5], [860, 540]], u1, { color: '#fff', width: 2.2, alpha: .9 }));
    [1.50, 1.40, 1.31, 1.23].forEach((n, j) => {
      const st = Math.sin(Math.atan2(420, 210)) / n, dx = 310 * st / Math.sqrt(1 - st * st);
      ray([[860, 540], [860 + dx, 850]], u2, { color: WAVES[j], width: 3 });
    });
    label(L('示意图：色散已夸大', 'diagram: dispersion exaggerated'), 404, 826, { color: C.faint, alpha: up(t, 13.6) });
    // measured indices
    panel(1400, 400, 420, 450);
    label(L('折射率随波长变化', 'refractive index by wavelength'), 1432, 450, { color: C.soft });
    [['glass', L('玻璃', 'glass')], ['water', L('水', 'water')], ['ice', L('冰', 'ice')]].forEach(([k, name], i) => {
      const y = 500 + i * 112, f = N_OF[k], n0 = f(400), n1 = f(700), grow = seg(t, 12.2 + i * .35, 13.6 + i * .35);
      txt(name, 1432, y + 30, { size: 26, weight: 500, track: L(.1, 0) });
      for (let s = 0; s < 60 * grow; s++) {
        const la = 400 + 5 * s, lb = la + 5, xa = 1530 + s * 4.2, xb = xa + 4.2;
        stroke([[xa, y + 64 - 56 * (f(la) - n1) / (n0 - n1)], [xb, y + 64 - 56 * (f(lb) - n1) / (n0 - n1)]], { color: wave(la, 1.2), width: 3.5 });
      }
      txt(n0.toFixed(3), 1530, y + 92, { size: 19, color: C.mute, weight: 500 });
      txt(n1.toFixed(3), 1782, y + 92, { size: 19, color: C.mute, weight: 500, align: 'right' });
    });
    g.restore();
  }
  // absorption: why deep water is blue
  if (kelp > 0) {
    image('kelp', 0, 0, 1920, 1080, { alpha: kelp, zoom: 1.03 + .06 * seg(t, 16.6, 23), cx: .5, cy: .45 });
    const a = up(t, 17.6, .8);
    panel(120, 190, 600, 430, a);
    g.save(); g.globalAlpha *= a;
    label(L('光在纯水里还剩多少', 'light left in pure water'), 156, 244, { color: C.soft });
    const ax = 176, ay = 540, aw = 420, ah = 230;
    stroke([[ax, ay - ah], [ax, ay], [ax + aw, ay]], { color: 'rgba(255,255,255,.3)', width: 1.5 });
    [0, 5, 10, 15, 20].forEach(d => txt(d + ' m', ax + aw * d / 20, ay + 32, { align: 'center', size: 18, color: C.mute, weight: 500 }));
    txt('100%', ax - 10, ay - ah + 6, { align: 'right', size: 16, color: C.mute, weight: 500 }); txt('0', ax - 10, ay + 6, { align: 'right', size: 16, color: C.mute, weight: 500 });
    ABSORB.forEach(([l, k], i) => {
      const n = Math.round(80 * seg(t, 18.0 + i * .3, 20.2 + i * .3)), pts = [];
      for (let s = 0; s <= n; s++) pts.push([ax + aw * s / 80, ay - ah * Math.exp(-k * 20 * s / 80)]);
      stroke(pts, { color: wave(l, 1.25), width: 3.5, glow: true, blur: 8 });
      txt(l + ' nm', ax + aw * .4 + 10, ay - ah * Math.exp(-k * 8) - 10, { size: 18, weight: 600, color: wave(l, 1.25), alpha: up(t, 19.0 + i * .3, .5), shadow: true });
    });
    g.restore();
  }
});

/* ================= 4 · wavelength reconnection ================= */
const W4 = warp([[0, 0], [7.6, 6.4], [14.2, 11.4], [22.4, 17.9], [32, 25]]);
scene(91, 123, t => {
  t = W4(t);
  const CAM = [300, 230], SURF = 400, FLOOR = 790, P = 820, V = 1200;
  const spread = [1151, 1181, 1214, 1255], enter = [869, 839, 806, 765];       // phase 1 floor hits, phase 3 surface points
  const a = io(t, .3, 25, .8, .6);
  g.save(); g.globalAlpha *= a;
  const water = g.createLinearGradient(0, SURF, 0, FLOOR);
  water.addColorStop(0, 'rgba(40,110,210,.26)'); water.addColorStop(1, 'rgba(14,50,120,.34)');
  g.fillStyle = water; g.fillRect(160, SURF, 1600, FLOOR - SURF);
  const surf = [];
  for (let x = 160; x <= 1760; x += 20) surf.push([x, SURF + 2.5 * Math.sin(x * .021 + t * .9) + 1.5 * Math.sin(x * .047 - t * 1.3)]);
  stroke(surf, { color: 'rgba(170,215,255,.85)', width: 2.5 });
  for (let x = 160; x < 1760; x += 64) { block(x, FLOOR, 64, '#3b3627', '#5a523a'); block(x, FLOOR + 64, 64, '#252118'); }
  g.save(); g.translate(CAM[0], CAM[1]); g.rotate(Math.atan2(170, 520)); cameraIcon(0, 0); g.restore();
  label(L('相机', 'camera'), 190, 156); label(L('水面', 'water surface'), 1310, SURF - 18, { align: 'right' });
  const m = eio(seg(t, 11.6, 13.9)), lone = ease(seg(t, 6.4, 7.4)) * (1 - ease(seg(t, 11.3, 12.1)));
  // in air: one ray, later one per wavelength
  ray([CAM, [P, SURF]], seg(t, .9, 2.1), { color: '#fff', width: 3, alpha: 1 - m });
  WAVES.forEach((c, j) => {
    const sx = lerp(P, enter[j], m), fx = lerp(spread[j], V, m), alpha = j === 1 ? 1 : lerp(1, .14, lone);
    if (m > 0) ray([CAM, [sx, SURF]], 1, { color: c, width: 2.2, alpha: m * .9 });
    ray([[sx, SURF], [fx, FLOOR]], eo(seg(t, 2.2, 3.8)), { color: c, width: 3, alpha });
    if (t > 3.8) dot(fx, FLOOR, 7, { color: '#fff', glow: c, alpha });
  });
  txt(L('四个波长，四条光路', 'four wavelengths, four paths'), 1203, 748, { align: 'center', size: L(26, 24), alpha: io(t, 3.9, 6.6), track: L(.08, 0), shadow: true });
  txt(L('只有主波长有贡献', 'only the hero wavelength contributes'), 1203, 748, { align: 'center', size: L(26, 24), alpha: io(t, 7.0, 11.4), track: L(.08, 0), shadow: true });
  if (m > 0) {
    ring(V, FLOOR, 16 + 4 * Math.sin(t * 3), { color: '#fff', width: 2.5, alpha: m });
    txt(L('首个散射点', 'first scattering vertex'), V, 842, { align: 'center', size: L(26, 24), alpha: m, track: L(.08, 0), shadow: true });
    // the film: every wavelength at its own position
    const d = [.9505, .3107], n = [-.3107, .9505], fc = [CAM[0] + 92 * d[0], CAM[1] + 92 * d[1]];
    stroke([[fc[0] - 46 * n[0], fc[1] - 46 * n[1]], [fc[0] + 46 * n[0], fc[1] + 46 * n[1]]], { color: 'rgba(255,255,255,.5)', width: 2, alpha: m });
    WAVES.forEach((c, j) => { const o = (enter[j] - P) * .55; dot(fc[0] + o * n[0], fc[1] + o * n[1], 5.5, { color: c, glow: true, alpha: m }); });
    label(L('各自的成像位置', 'each at its own film position'), 150, 352, { alpha: m, color: C.soft });
  }
  g.restore();
  // a raw render without reconnection: what the colour noise looks like
  const crop = DATA.recon?.crop || { zoom: 2.4, cx: .5, cy: .62 };
  const off = up(t, 6.8, .8) * a;
  if (off > 0) {
    image('reconOff', 1330, 150, 470, 264, { alpha: off, r: 12, nearest: true, ...crop });
    box(1330, 150, 470, 264, { r: 12, stroke: 'rgba(255,255,255,.2)', alpha: off });
    label(L('未重连 · 未降噪的原始渲染', 'no reconnection · raw render'), 1346, 396, { alpha: off, color: C.text, shadow: true });
  }
  // what was measured: a cleaner sample that costs more; at equal time the outcome depends on the case
  const r = DATA.recon, facts = up(t, 17.6, .8) * a;
  if (r && facts > 0) {
    const x = 1270, w = 530, rows = r.rows.length;
    panel(x, 444, w, 250 + 44 * rows, facts);
    g.save(); g.globalAlpha *= facts;
    const change = ([off, on]) => { const c = Math.round(100 * (on / off - 1)); return (c > 0 ? '+' : c < 0 ? '−' : '') + Math.abs(c) + '%'; };
    const small = (zh, en, xx, yy, o = {}) => txt(L(zh, en), xx, yy, { size: L(22, 20), weight: 500, track: L(.14, .01), color: C.soft, ...o });
    let y = 490;
    small('参考程序 · 每个样本', 'Reference program, per sample', x + 32, y);
    txt(L(`方差 ÷ ${r.ref.variance}`, `variance ÷ ${r.ref.variance}`), x + 32, y + 46, { size: 30, weight: 400 });
    txt(L(`耗时 × ${r.ref.cost}`, `time × ${r.ref.cost}`), x + 280, y + 46, { size: 30, weight: 400 });
    y += 96;
    stroke([[x + 32, y - 24], [x + w - 32, y - 24]], { color: 'rgba(255,255,255,.14)', width: 1 });
    small(`等时间 ${r.seconds} 秒 · 估计误差的变化`, `Equal time, ${r.seconds} s: change in estimated error`, x + 32, y + 8);
    r.rows.forEach((row, i) => {
      const yy = y + 54 + 44 * i;
      txt(row.size, x + 32, yy, { size: 24, weight: 500, color: C.mute });
      row.pairs.forEach((pair, k) => txt(change(pair), x + w - 32 - 118 * (row.pairs.length - 1 - k), yy, { size: 26, weight: 500, align: 'right', color: pair[1] > pair[0] ? C.r : C.gr }));
    });
    y += 54 + 44 * rows;
    small('游戏场景，每格一组对比', 'A game scene; one pair of runs per number', x + 32, y - 8, { size: L(18, 17), color: C.faint });
    small('relMSE：渲染器自身的方差估计', 'relMSE: the renderer’s own variance estimate', x + 32, y + 18, { size: L(18, 17), color: C.faint });
    g.restore();
  }
});

/* ================= 5 · Adaptive ================= */
const W5 = warp([[0, 0], [6.4, 6.0], [14.8, 12.8], [21.6, 19.0], [28, 25]]);
scene(123, 151, t => {
  t = W5(t);
  const T_ = window.TILES;
  // later the view moves in on the part of the image with the most bidirectional tiles
  const focus = T_?.focus || { cx: .5, cy: .5 }, z = 1 + .9 * eio(seg(t, 12.6, 16.4));
  const cx = lerp(.5, focus.cx, eio(seg(t, 12.6, 16.4))), cy = lerp(.5, focus.cy, eio(seg(t, 12.6, 16.4)));
  g.save();
  g.translate(960, 540); g.scale(z, z); g.translate(-1920 * clamp(cx, .5 / z, 1 - .5 / z), -1080 * clamp(cy, .5 / z, 1 - .5 / z));
  image('adFinal', 0, 0, 1920, 1080);
  const grid = io(t, .8, 19.6, 1.2, .8), show = grid * (1 - .55 * ease(seg(t, 16.6, 18.4)));      // the map thins out: the image under it
  if (T_ && grid > 0) {
    const cw = 1920 / T_.x, chh = 1080 / T_.y, sweep = seg(t, 5.2, 10) * 1.12, kmax = T_.kmax || 1;
    g.fillStyle = `rgba(6,8,11,${.36 * show})`; g.fillRect(0, 0, 1920, 1080);
    for (let j = 0; j < T_.y; j++) for (let i = 0; i < T_.x; i++) {
      const v = T_.rows[j][i], at = i / T_.x * .7 + j / T_.y * .25 + .09 * rnd(j * T_.x + i), u = ease(seg(sweep, at, at + .06));
      if (u <= 0) continue;
      g.globalAlpha = show * u;
      g.fillStyle = v === 'B' ? 'rgba(255,176,31,.66)' : `rgba(77,116,255,${.1 + .58 * v / kmax})`;
      g.fillRect(i * cw + .6, j * chh + .6, cw - 1.2, chh - 1.2);
    }
    g.globalAlpha = show * (T_.x > 100 ? .09 : .16); g.strokeStyle = '#fff'; g.lineWidth = 1 / z; g.beginPath();
    for (let i = 1; i < T_.x; i++) { g.moveTo(i * cw, 0); g.lineTo(i * cw, 1080); }
    for (let j = 1; j < T_.y; j++) { g.moveTo(0, j * chh); g.lineTo(1920, j * chh); }
    g.stroke();
    g.globalAlpha = 1;
  }
  g.restore();
  if (T_ && grid > 0) {
    const lg = up(t, 6.2, .8) * grid;
    panel(1180, 150, 620, 190, lg);
    box(1216, 190, 26, 26, { r: 5, fill: 'rgba(255,176,31,.9)', alpha: lg });
    txt(L('双向估计器', 'bidirectional estimator'), 1258, 212, { size: L(26, 24), alpha: lg, track: L(.06, 0) });
    txt((T_.bidir || 0).toLocaleString('en-US'), 1764, 212, { size: 26, weight: 600, alpha: lg, align: 'right' });
    box(1216, 240, 26, 26, { r: 5, fill: 'rgba(77,116,255,.95)', alpha: lg });
    txt(L('引导路径追踪', 'guided path tracing'), 1258, 262, { size: L(26, 24), alpha: lg, track: L(.06, 0) });
    txt((T_.pt || 0).toLocaleString('en-US'), 1764, 262, { size: 26, weight: 600, alpha: lg, align: 'right' });
    label(L(`越亮的分块采样越多：每次迭代 1–${T_.kmax} 个`, `brighter tiles take more samples: 1–${T_.kmax} per iteration`), 1216, 310, { alpha: lg, size: L(20, 16) });
    const topg = g.createLinearGradient(0, 0, 0, 240);
    topg.addColorStop(0, 'rgba(6,8,11,.7)'); topg.addColorStop(1, 'rgba(6,8,11,0)');
    g.save(); g.globalAlpha = grid; g.fillStyle = topg; g.fillRect(0, 0, 1100, 240); g.restore();
    label(T_.note ? L(T_.note.zh, T_.note.en) : '', 120, 150, { alpha: lg, color: C.soft, shadow: true });
  }
  // what the paper proves
  const proof = up(t, 19.4, .9);
  if (proof > 0) {
    shade(.8 * proof);
    const rise = 14 * (1 - proof);
    txt(L('平均之后，依然无偏', 'Averaged, and still unbiased'), 960, 420 + rise, { align: 'center', size: L(80, 72), weight: 300, alpha: proof, track: L(.14, -.01), stretch: L('normal', 'semi-expanded') });
    spectrumLine(960 - 150 * proof, 468 + rise, 300 * proof, 2, proof);
    txt('E [ ( X₁ + X₂ + ⋯ + Xₙ ) / n ]  =  I', 960, 560 + rise, { align: 'center', size: 44, weight: 400, color: C.soft, alpha: up(t, 20.0, .8), track: .03 });
    txt(L('迭代数固定；每次迭代用哪种估计器，只由已完成的迭代决定', 'A fixed number of iterations; the estimator of each is decided by finished iterations only'), 960, 640 + rise,
      { align: 'center', size: L(26, 24), color: C.mute, alpha: up(t, 20.8, .8), track: L(.06, 0) });
    txt(L('合并焦散光子时为一致估计，带有限半径的偏差', 'With photon merging the estimate is consistent: it has a finite-radius bias'), 960, 686 + rise,
      { align: 'center', size: L(22, 20), color: C.faint, alpha: up(t, 21.4, .8), track: L(.06, 0) });
  }
});

/* ================= 6 · under water, measured ================= */
const W6 = warp([[0, 0], [7.4, 7.0], [14.0, 12.4], [22, 19]]);
scene(151, 173, t => {
  t = W6(t);
  const dia = io(t, .3, 6.6, .8, .8);
  if (dia > 0) {
    g.save(); g.globalAlpha *= dia;
    const water = g.createLinearGradient(0, 250, 0, 850);
    water.addColorStop(0, 'rgba(40,120,220,.3)'); water.addColorStop(1, 'rgba(10,40,100,.3)');
    g.fillStyle = water; g.fillRect(120, 250, 1680, 600);
    const surf = [];
    for (let x = 120; x <= 1800; x += 20) surf.push([x, 250 + 3 * Math.sin(x * .02 + t) + 2 * Math.sin(x * .05 - t * 1.4)]);
    stroke(surf, { color: 'rgba(170,215,255,.85)', width: 2.5 });
    label(L('水面', 'surface'), 1780, 232, { align: 'right' });
    box(330, 570, 1250, 60, { fill: 'rgba(255,255,255,.07)' });
    stroke([[330, 570], [1580, 570]], { color: 'rgba(255,255,255,.28)', width: 1.5, dash: [8, 8] });
    stroke([[330, 630], [1580, 630]], { color: 'rgba(255,255,255,.28)', width: 1.5, dash: [8, 8] });
    ray([[330, 600], [1580, 600]], eo(seg(t, .9, 2.6)), { color: '#fff', width: 3 });
    cameraIcon(318, 600);
    label(L('视线', 'line of sight'), 1600, 608, { color: C.soft });
    for (let k = 0; k < 11; k++) {            // light bent by the waves: neighbouring rays cross on the line of sight
      const x0 = 420 + 110 * k, dir = k % 2 ? -1 : 1, x1 = x0 + dir * 94;
      stroke([[x0, 250], [x1, 850]], { color: 'rgba(255,240,200,.22)', width: 2 });
      for (let s = 0; s < 9; s++) {
        const u = (s / 9 + t * .09 + rnd(k * 16 + s) * .1) % 1, x = lerp(x0, x1, u), y = lerp(250, 850, u), inside = Math.abs(y - 600) < 30 && x > 330 && x < 1580;
        dot(x, y, inside ? 6 : 3.2, { color: inside ? '#7fe9ff' : '#fff7e0', alpha: inside ? 1 : .42, glow: inside ? '#35d0ff' : false, blur: 20 });
      }
    }
    txt(L('焦散光子', 'caustic photons'), 960, 500, { align: 'center', size: L(28, 26), color: '#aef1ff', alpha: up(t, 2.4), track: L(.1, 0), shadow: true });
    g.restore();
  }
  const reef = io(t, 6.3, 12.0, .8, .7);
  if (reef > 0) {
    image('reefControl', 70, 270, 870, 489, { alpha: reef, r: 14, nearest: true });
    image('reefBeam', 980, 270, 870, 489, { alpha: reef, r: 14, nearest: true });
    box(70, 270, 870, 489, { r: 14, stroke: 'rgba(255,255,255,.16)', alpha: reef }); box(980, 270, 870, 489, { r: 14, stroke: 'rgba(255,255,255,.16)', alpha: reef });
    label(L('对照组 · 点连接与路径追踪', 'control · point connections and path tracing'), 90, 800, { alpha: reef, color: C.soft });
    label(L('相机光束 · v0.2', 'camera beam · v0.2'), 1000, 800, { alpha: reef, color: C.soft });
    label(L('一个场景，这个机位也用于调参：不代表普遍提速', 'one scene, and this view was also used for tuning: not a general speedup'), 960, 846, { align: 'center', alpha: reef * up(t, 8.0, .8), color: C.faint });
    txt('−79.6%', 960, 206, { align: 'center', size: 96, weight: 300, alpha: reef * up(t, 7.0, .8), stretch: 'semi-expanded', color: C.a });
    label(L('随机种子之间的差异 · 每幅 22 秒 · 480 × 270 · 未降噪', 'variation between seeds · 22 s per render · 480 × 270 · no denoiser'), 960, 246, { align: 'center', alpha: reef * up(t, 7.4, .8) });
  }
  const cards = [
    ['20.3% → 8.0%', L('林下的近黑像素', 'near-black pixels under the canopy'), L('v0.1.0 → v0.2 · 同机位实机画面', 'v0.1.0 → v0.2 · matched in-game views')],
    ['14.96 → 1.65', L('远处松林的边缘闪烁', 'edge flicker on distant pines'), L('去除相机运动后的亮度变化，0–255', 'brightness change with camera motion removed, 0–255')],
    ['14–37 ms', L('微电影每帧的 GPU 耗时', 'GPU time per frame of the short film'), L('全部 3,120 帧 · 2560 × 1440 · RTX 5060 笔记本 GPU', 'all 3,120 frames · 2560 × 1440 · RTX 5060 Laptop GPU')],
  ];
  cards.forEach(([v, l, s], i) => {
    const a = up(t, 12.0 + .3 * i, .8) * (1 - ease(seg(t, 18.4, 19))), x = 120 + 570 * i, dy = 18 * (1 - up(t, 12.0 + .3 * i, .8));
    if (a <= 0) return;
    panel(x, 330 + dy, 540, 300, a);
    spectrumLine(x + 40, 378 + dy, 44, 2, a);
    txt(v, x + 40, 476 + dy, { size: 62, weight: 300, alpha: a, stretch: 'semi-expanded' });
    txt(l, x + 40, 536 + dy, { size: L(28, 25), alpha: a, track: L(.06, 0) });
    txt(s, x + 40, 582 + dy, { size: L(20, 18), alpha: a, color: C.mute, track: L(.06, 0) });
  });
  label(L('方法与数据：docs/validation.md · 论文：github.com/aidenljk/PRISM', 'methods and data: docs/validation.md · papers: github.com/aidenljk/PRISM'), 960, 720,
    { align: 'center', alpha: up(t, 13.4, .8) * (1 - ease(seg(t, 18.4, 19))) });
});

/* ================= 7 · end ================= */
scene(173, 181, t => {
  const a = io(t, .4, 8, 1.0, 1.2), rise = 12 * (1 - eo(seg(t, .4, 1.8)));
  txt('SpectralGI', 960, 500 + rise, { align: 'center', size: 124, weight: 760, stretch: 'expanded', track: -.012, alpha: a });
  spectrumLine(960 - 190 * eo(seg(t, .8, 2.4)), 548 + rise, 380 * eo(seg(t, .8, 2.4)), 2, a);
  txt(L('为 Minecraft 带来路径追踪', 'Path tracing for Minecraft'), 960, 628 + rise, { align: 'center', size: L(36, 34), alpha: a * up(t, 1.2, .9), track: L(.24, .04), color: C.soft });
  txt('spectralgi.logicneko.com', 960, 700 + rise, { align: 'center', size: 26, weight: 500, alpha: a * up(t, 1.8, .9), track: .12, color: C.mute });
  txt('Music: ‘Aphelion’ by Scott Buckley · CC BY 4.0 · www.scottbuckley.com.au', 960, 926, { align: 'center', size: 21, alpha: .85 * a, color: C.mute, track: .05 });
  txt('Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.', 960, 962, { align: 'center', size: 18, alpha: .7 * a, color: C.mute, track: .04 });
});
