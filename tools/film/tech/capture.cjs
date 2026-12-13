// Renders 'How Light Travels' in a browser, frame by frame:
//   node capture.cjs --lang zh|en --w 2560 --assets <dir> --video <file.mkv> [--from S --to S] [--subs 0] [--ffmpeg <exe>]
//                    [--no-gpu]   (the browser draws without the GPU: for when a render has it)
//   node capture.cjs --lang zh --w 1280 --assets <dir> --times 3,12.5,40 --out <dir>      (stills, for checking)
// Needs playwright-core (NODE_PATH) and Chrome (CHROME). The page is served from this folder, /fonts/ from --fonts
// (Archivo.ttf, NotoSansSC.ttf) and /assets/ from --assets (tech.py prepares it).
const { chromium } = require('playwright-core');
const fs = require('node:fs'), path = require('node:path'), { spawn } = require('node:child_process');
const arg = (k, d) => { const i = process.argv.indexOf('--' + k); return i > 0 ? process.argv[i + 1] : d; };
const here = __dirname, lang = arg('lang', 'zh'), w = +arg('w', 1920), h = Math.round(w * 9 / 16);
const assets = path.resolve(arg('assets', path.join(here, 'assets')));
const fonts = path.resolve(arg('fonts', path.join(here, '../../../../site/tools/fonts')));
const types = { '.html': 'text/html', '.js': 'text/javascript', '.json': 'application/json', '.png': 'image/png', '.jpg': 'image/jpeg', '.webp': 'image/webp', '.ttf': 'font/ttf' };
(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || 'C:/Program Files/Google/Chrome/Application/chrome.exe', headless: true,
    args: ['--force-color-profile=srgb', '--disable-lcd-text', '--font-render-hinting=none', ...(process.argv.includes('--no-gpu') ? ['--disable-gpu'] : [])] });
  const page = await browser.newPage({ viewport: { width: w, height: h }, deviceScaleFactor: 1 });
  page.on('pageerror', e => { console.error('page error:', e.message); process.exitCode = 1; });
  await page.route('http://film.local/**', route => {
    const p = decodeURIComponent(new URL(route.request().url()).pathname);
    const file = p.startsWith('/assets/') ? path.join(assets, p.slice(8)) : p.startsWith('/fonts/') ? path.join(fonts, p.slice(7)) : path.join(here, p === '/' ? 'index.html' : p.slice(1));
    fs.readFile(file, (err, body) => err ? route.fulfill({ status: 404, body: '' }) : route.fulfill({ status: 200, body, contentType: types[path.extname(file)] || 'application/octet-stream' }));
  });
  await page.goto(`http://film.local/index.html?w=${w}&lang=${lang}&subs=${arg('subs', '1')}`);
  await page.evaluate(() => film.ready);
  const fps = 24, duration = await page.evaluate(() => film.duration);
  // PNG through the DevTools protocol with the fast deflate setting: lossless, and twice as fast as page.screenshot
  const cdp = await page.context().newCDPSession(page);
  const shot = async t => {
    await page.evaluate(s => film.draw(s), t);
    return Buffer.from((await cdp.send('Page.captureScreenshot', { format: 'png', optimizeForSpeed: true })).data, 'base64');
  };
  if (arg('times')) {
    const out = path.resolve(arg('out', 'frames'));
    fs.mkdirSync(out, { recursive: true });
    for (const t of arg('times').split(',').map(Number)) fs.writeFileSync(path.join(out, `${lang}-${t.toFixed(2).padStart(6, '0')}.png`), await shot(t));
  } else {
    const n0 = Math.round(+arg('from', 0) * fps), n1 = Math.round(+arg('to', duration) * fps);
    // RGB all the way: cut.py converts to YUV with the right matrix
    const ff = spawn(arg('ffmpeg', 'ffmpeg'), ['-hide_banner', '-loglevel', 'error', '-y', '-f', 'image2pipe', '-framerate', String(fps), '-c:v', 'png', '-i', '-',
      '-c:v', 'libx264rgb', '-preset', 'veryfast', '-crf', '6', '-r', String(fps), path.resolve(arg('video'))], { stdio: ['pipe', 'inherit', 'inherit'] });
    for (let n = n0; n < n1; n++) {
      if (!ff.stdin.write(await shot(n / fps))) await new Promise(r => ff.stdin.once('drain', r));
      if ((n - n0) % 240 === 0) console.log(`${lang}: frame ${n - n0} of ${n1 - n0}`);
    }
    ff.stdin.end();
    await new Promise((res, rej) => ff.on('close', c => c ? rej(new Error('ffmpeg exit ' + c)) : res()));
  }
  await browser.close();
})().catch(e => { console.error(e); process.exit(1); });
