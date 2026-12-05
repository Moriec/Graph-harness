import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const css = readFileSync(new URL('./theme.css', import.meta.url), 'utf8');
const palette = new Map([...css.matchAll(/--([\w-]+):\s*#([\da-f]{6});/gi)].map(([, name, hex]) =>
  [name, hex.match(/../g).map(channel => Number.parseInt(channel, 16))]));

function luminance(name) {
  const [red, green, blue] = palette.get(name).map(channel => {
    const value = channel / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue;
}

function checkContrast(foreground, background, minimum) {
  const first = luminance(foreground);
  const second = luminance(background);
  const ratio = (Math.max(first, second) + 0.05) / (Math.min(first, second) + 0.05);
  assert.ok(ratio >= minimum, `${foreground} on ${background}: ${ratio.toFixed(2)} < ${minimum}`);
}

test('labels, primary controls and semantic feedback remain legible on dark surfaces', () => {
  for (const [foreground, background] of [
    ['text', 'raised'], ['muted', 'button-hover'], ['quiet', 'control'], ['accent', 'accent-soft'],
    ['ink', 'accent'], ['warning', 'warning-bg'], ['error', 'error-bg'], ['success', 'panel'],
  ]) checkContrast(foreground, background, 4.5);
});

test('keyboard focus and graph connections stand out from their backgrounds', () => {
  checkContrast('focus', 'accent-soft', 3);
  checkContrast('line-strong', 'control', 3);
  checkContrast('edge', 'canvas', 3);
});
