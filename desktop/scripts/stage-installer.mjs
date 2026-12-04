import { copyFileSync, mkdirSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const [target, version] = process.argv.slice(2);
if (!/^(windows-x64|macos-arm64|macos-x64)$/.test(target ?? '')
    || !/^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$/.test(version ?? '')) {
  throw new Error('Expected a supported target and release version.');
}

const out = fileURLToPath(new URL('../out/', import.meta.url));
const make = join(out, 'make');
const extension = target === 'windows-x64' ? '.exe' : '.dmg';
const installers = readdirSync(make, { recursive: true, withFileTypes: true })
  .filter((entry) => entry.isFile() && entry.name.endsWith(extension));
if (installers.length !== 1) {
  throw new Error(`Expected one ${extension} installer, found ${installers.length}.`);
}

const [installer] = installers;
const release = join(out, 'release');
mkdirSync(release, { recursive: true });
copyFileSync(
  join(installer.parentPath, installer.name),
  join(release, `graph-harness-${version}-${target}${extension}`),
);
