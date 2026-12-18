const { execFileSync } = require('node:child_process');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');

// On Windows Chromium releases the profile lock only after Electron exits.
const profile = mkdtempSync(join(tmpdir(), 'harness-electron-test-'));
try {
  execFileSync(require('electron'), [join(__dirname, 'electron-regression.mjs'), ...process.argv.slice(2)], {
    env: { ...process.env, HARNESS_TEST_PROFILE: profile },
    stdio: 'inherit',
  });
} finally {
  rmSync(profile, { recursive: true, force: true, maxRetries: 5 });
}
