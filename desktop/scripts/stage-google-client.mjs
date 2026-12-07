import { chmodSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';

export function stageGoogleClient(bundleDir, registrationFile) {
  const output = join(bundleDir, 'google-calendar-desktop-client.json');
  if (registrationFile && resolve(output) === resolve(registrationFile)) {
    throw Error('Use the original Desktop OAuth client file outside the bundle directory.');
  }
  rmSync(output, { force: true });
  if (!registrationFile) return;
  let registration;
  try {
    const stat = statSync(registrationFile);
    if (!stat.isFile() || stat.size > 32768) throw Error();
    registration = JSON.parse(readFileSync(registrationFile, 'utf8')).installed;
  } catch {
    throw Error('Cannot read the Google Desktop OAuth application registration.');
  }
  const { client_id, client_secret } = registration ?? {};
  if (typeof client_id !== 'string' || !/^[\w.-]+\.apps\.googleusercontent\.com$/.test(client_id) ||
      typeof client_secret !== 'string' || !client_secret.trim()) {
    throw Error('Expected a Google Desktop OAuth client registration.');
  }
  writeFileSync(output, JSON.stringify({ installed: { client_id, client_secret } }), { flag: 'wx', mode: 0o600 });
  // The distributed app registration must be readable by each user of a shared install.
  // Owner refresh credentials are never bundled.
  if (process.platform !== 'win32') chmodSync(output, 0o644);
}
