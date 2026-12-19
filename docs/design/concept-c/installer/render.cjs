const fs = require("node:fs");
const { pathToFileURL } = require("node:url");
const { join } = require("node:path");
const { createHash } = require("node:crypto");
const { chromium } = require("playwright-core");
const { GIFEncoder } = require("gifenc");

const duration = 4800,
  delay = 40;
// One palette for the whole loop prevents static text from flickering.
const palette = Array.from({ length: 128 }, (_, i) => [i * 2, i * 2, i * 2]);
for (const [a, b, n] of [
  [[28, 28, 28], [139, 188, 255], 64],
  [[112, 112, 112], [139, 188, 255], 32],
  [[139, 188, 255], [204, 204, 204], 16],
  [[139, 188, 255], [171, 208, 255], 16],
]) {
  for (let i = 1; i <= n; i++)
    palette.push(a.map((x, j) => Math.round(x + ((b[j] - x) * i) / n)));
}
const cache = new Map();
function indexed(raw) {
  const pixels = new Uint8Array(raw.length / 4);
  for (let i = 0, j = 0; i < raw.length; i += 4, j++) {
    const key = raw.readUInt32LE(i);
    if (!cache.has(key)) {
      let min = Infinity;
      palette.forEach(([r, g, b], h) => {
        const diff =
          (raw[i] - r) ** 2 + (raw[i + 1] - g) ** 2 + (raw[i + 2] - b) ** 2;
        if (diff < min) {
          min = diff;
          cache.set(key, h);
        }
      });
    }
    pixels[j] = cache.get(key);
  }
  return pixels;
}

async function main() {
  const browser = await chromium.launch({ channel: "msedge" });
  try {
    const page = await browser.newPage();
    await page.goto(pathToFileURL(join(__dirname, "execution.html")).href);
    await page.evaluate(() => toggle(false));
    const [width, height] = await page.evaluate(() => [c.canvas.width, c.canvas.height]);
    const gif = GIFEncoder();
    let first;
    for (let t = 0; t <= duration; t += delay) {
      const frame = await page.evaluate((t) => {
        render(t, false);
        const { width, height } = c.canvas;
        const data = c.getImageData(0, 0, width, height).data;
        let s = "";
        for (let i = 0; i < data.length; i += 32000)
          s += String.fromCharCode(...data.subarray(i, i + 32000));
        return btoa(s);
      }, t);
      const raw = Buffer.from(frame, "base64");
      if (raw.length !== width * height * 4)
        throw Error("Unexpected canvas size");
      if (t === 0) first = raw;
      if (t === duration) {
        if (!first.equals(raw)) throw Error("Loop endpoints differ");
        break;
      }
      gif.writeFrame(indexed(raw), width, height, {
        palette: t ? undefined : palette,
        delay,
        repeat: 0,
      });
    }
    gif.finish();
    const bytes = gif.bytes();
    const target = join(__dirname, "generated.gif");
    fs.writeFileSync(target, bytes);
    console.log(
      browser.version(),
      target,
      createHash("sha256").update(bytes).digest("hex"),
    );
    console.log(
      fs.readFileSync(join(__dirname, "installer.gif")).equals(bytes)
        ? "Exact match"
        : "Different from installer.gif. Review before replacing.",
    );
  } finally {
    await browser.close();
  }
}
main().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
