// Render Mermaid .mmd files to PNG using headless Edge.
import { readFileSync, existsSync } from 'node:fs';
import { resolve, dirname, basename } from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';

const __dirname = dirname(fileURLToPath(import.meta.url));
const files = process.argv.slice(2);
const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
if (!existsSync(EDGE)) throw new Error('Edge not found: ' + EDGE);

const browser = await puppeteer.launch({
  executablePath: EDGE,
  headless: 'new',
  args: ['--no-sandbox', '--disable-gpu', '--hide-scrollbars', '--font-render-hinting=none'],
});

try {
  for (const f of files) {
    const src = resolve(__dirname, f);
    const code = readFileSync(src, 'utf8');
    const out = src.replace(/\.mmd$/i, '.png');

    const page = await browser.newPage();
    await page.setViewport({ width: 2200, height: 1600, deviceScaleFactor: 3 });
    page.on('pageerror', (e) => console.log('  [pageerror]', String(e).slice(0, 200)));

    await page.setContent(
      `<!DOCTYPE html><html><head><meta charset="utf-8">
       <style>
         html,body{margin:0;padding:24px;background:#ffffff;
           font-family:"Microsoft YaHei","SimHei",sans-serif;}
         #host{display:inline-block;}
       </style></head><body><div id="host"></div></body></html>`,
      { waitUntil: 'domcontentloaded' }
    );

    // Load mermaid from local node_modules via a file module shim.
    await page.addScriptTag({
      path: resolve(__dirname, 'node_modules', 'mermaid', 'dist', 'mermaid.min.js'),
    });
    await page.waitForFunction('typeof window.mermaid !== "undefined"', { timeout: 30000 });

    const ok = await page.evaluate(async (src) => {
      mermaid.initialize({
        startOnLoad: false,
        theme: 'default',
        securityLevel: 'loose',
        fontFamily: '"Microsoft YaHei","SimHei",sans-serif',
        flowchart: { htmlLabels: true, curve: 'basis', padding: 25, nodeSpacing: 70, rankSpacing: 110 },
        state: { nodeSpacing: 70, rankSpacing: 110, fontSize: 17 },
        themeVariables: { fontSize: '17px' },
      });
      const { svg } = await mermaid.render('d' + Date.now(), src);
      document.getElementById('host').innerHTML = svg;
      return true;
    }, code);

    await new Promise((r) => setTimeout(r, 1200));

    const dims = await page.evaluate(() => {
      const svg = document.querySelector('#host svg');
      if (!svg) return null;
      // Mermaid sets viewBox; width/height may be "100%", so read viewBox first.
      let w = 0, h = 0;
      const vb = svg.getAttribute('viewBox');
      if (vb) {
        const p = vb.split(/[\s,]+/).map(Number);
        if (p.length === 4 && p[2] > 0 && p[3] > 0) { w = p[2]; h = p[3]; }
      }
      if (!w || !h) {
        const bb = svg.getBBox();
        w = bb.width; h = bb.height;
      }
      svg.setAttribute('width', String(Math.ceil(w)));
      svg.setAttribute('height', String(Math.ceil(h)));
      svg.style.maxWidth = 'none';
      svg.style.width = Math.ceil(w) + 'px';
      svg.style.height = Math.ceil(h) + 'px';
      return { w: Math.ceil(w), h: Math.ceil(h) };
    });
    if (!dims) throw new Error('no svg rendered for ' + f);

    await page.setViewport({
      width: dims.w + 60,
      height: dims.h + 60,
      deviceScaleFactor: 3,
    });
    await new Promise((r) => setTimeout(r, 800));

    const el = await page.$('#host');
    await el.screenshot({ path: out });
    console.log('rendered', basename(f), '->', basename(out), `${dims.w}x${dims.h}`);
    await page.close();
  }
} finally {
  await browser.close();
}
