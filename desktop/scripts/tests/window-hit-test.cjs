const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');

// Playwright dispatches clicks directly to Chromium, bypassing WM_NCHITTEST.
// Query the OS for this Electron window only, without moving the user's mouse.
const probe = `
Add-Type -TypeDefinition '
using System;
using System.Runtime.InteropServices;
public static class CaptionProbe {
  [StructLayout(LayoutKind.Sequential)] public struct Point {public int x, y;}
  [DllImport("user32.dll")] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
  [DllImport("user32.dll")] static extern bool ClientToScreen(IntPtr hwnd, ref Point point);
  [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr hwnd, uint msg, IntPtr w, IntPtr l);
  public static int Hit(long handle, int x, int y) {
    SetThreadDpiAwarenessContext(new IntPtr(-4));
    var hwnd = new IntPtr(handle);
    var pt = new Point {x=x, y=y};
    if (!ClientToScreen(hwnd, ref pt)) throw new Exception("Invalid test window");
    return SendMessage(hwnd, 0x84, IntPtr.Zero, new IntPtr((pt.y << 16) | (pt.x & 65535))).ToInt32();
  }
}';
$test = $env:GH_CAPTION_PROBE | ConvertFrom-Json
foreach ($point in $test.points) { [CaptionProbe]::Hit($test.handle, $point.x, $point.y) }
`;

module.exports = async function checkWindowHits(app, page) {
  if (process.platform !== 'win32') return;
  const handle = await app.evaluate(({ BrowserWindow }) =>
    BrowserWindow.getAllWindows()[0].getNativeWindowHandle().readUInt32LE());
  const points = await page.evaluate(() => {
    const header = [...document.querySelectorAll('.project-header')].find(el => el.checkVisibility());
    const targets = [document.querySelector('.nav-toggle'), ...header.querySelectorAll('button,summary,.page-title')];
    return targets.filter(el => el.checkVisibility()).map(el => {
      const r = el.getBoundingClientRect();
      return {
        label: el.title || el.getAttribute('aria-label') || el.textContent,
        x: Math.round((r.left + r.right) * devicePixelRatio / 2),
        y: Math.round((r.top + r.bottom) * devicePixelRatio / 2),
        expected: el.matches('.page-title') ? 2 : 1, // HTCAPTION vs HTCLIENT
      };
    });
  });
  const result = execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', probe], {
    windowsHide: true, encoding: 'utf8', timeout: 10000,
    env: { ...process.env, GH_CAPTION_PROBE: JSON.stringify({ handle, points }) },
  });
  const hits = result.trim().split(/\s+/).map(Number);
  points.forEach(({label, expected}, i) => assert.equal(hits[i], expected, 'Native window hit test: ' + label));
};
