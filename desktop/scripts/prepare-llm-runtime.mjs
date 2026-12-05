import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createReadStream, createWriteStream } from 'node:fs';
import {
  copyFileSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync,
  renameSync, rmSync, statSync, unlinkSync, writeFileSync,
} from 'node:fs';
import { basename, isAbsolute, join, relative, sep } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';

const pythonVersion = '3.12.16';
const pythonRelease = '20261201';
const litellmVersion = '1.112.2';
const targets = {
  'win32-x64': {
    python: 'x86_64-pc-windows-msvc',
    sha256: '67d952ecde2c1e0b8d1ccc2912944e44399a7b6d67e5d23184d63c8ae6e8f4fa',
    wheel: '05/c4/fda8a521baf99360c9741093f3f82bff0fd5bd6d0b7c60194743a1ee0c9f',
    wheelTag: 'win_amd64',
    wheelSha256: 'b86333f058698cf1d04e114077d978bcf4a3073e4ccf72100f26eb9f4812b408',
  },
  'darwin-arm64': {
    python: 'aarch64-apple-darwin',
    sha256: '0e261d16dc690890b864c7e4895dd353b2b90d53177822ad3c16c5949e1417c2',
    wheel: 'f6/06/cdb4f9c8c7db6b6a2291e51ea610a0abd55973d934db8da43fcbb9b28e04',
    wheelTag: 'macosx_11_0_arm64',
    wheelSha256: '2f044ba69d72957e261953883beb2717c4777960eabaa988768b4af8c57070e6',
  },
  'darwin-x64': {
    python: 'x86_64-apple-darwin',
    sha256: '5f511089f588c511ed3c26bbbc1de5047dcbead229d2a715160f4dd159c0180e',
    wheel: 'd4/f5/c37011726f92d8e43c85a5c845f2e393a268caa78197dbd6c36f7addba8d',
    wheelTag: 'macosx_10_12_x86_64',
    wheelSha256: '8e5ec5f4e5904551bcd1406b8f1ca81c5693b8a3e19411389708aa2535469e57',
  },
  'linux-arm64': {
    python: 'aarch64-unknown-linux-gnu',
    sha256: 'e1ce94941e27f99e4cdbabdfe5e82d05a35b76afbae977b8531d4afcd35b2566',
    wheel: '9e/37/35e469e32be5f945e54196ef9b7c6f02588e9dc99243941f748266748304',
    wheelTag: 'manylinux_2_28_aarch64',
    wheelSha256: '9b10a3e3116f0a5e43029d7d84359b8407a352a139b9ad67137b2b00ae0162c2',
  },
  'linux-x64': {
    python: 'x86_64-unknown-linux-gnu',
    sha256: 'ed82eead6b80ced86c75b6c7ecaa204e2dc4cb5b780eea0475f68414595afe55',
    wheel: '04/84/313a5a747ea9cf7cb46eda5885bfaab7e2f1d5540ae7832eb054139e8635',
    wheelTag: 'manylinux_2_28_x86_64',
    wheelSha256: '3ba10411e3ddd416b2f4dd32bb8bb39df33f13ae1357b6e5495ad3c3d844079b',
  },
};

const targetName = process.platform + '-' + process.arch;
const target = targets[targetName];
if (!target) throw new Error('No bundled LiteLLM runtime for ' + targetName);

const desktop = realpathSync(fileURLToPath(new URL('../', import.meta.url)));
const bundle = join(desktop, '.bundle');
mkdirSync(bundle, { recursive: true });
assertBundlePath(bundle);

const runtime = join(bundle, 'llm-runtime');
const pythonPath = process.platform === 'win32' ? 'python.exe' : join('bin', 'python3');
const stamp = 'runtime.json';
const manifest = JSON.stringify({ version: 2, pythonVersion, pythonRelease, litellmVersion, precompiled: true, ...target });
const bridgeSource = join(desktop, 'litellm', 'bridge.py');
const archiveName = ['cpython-' + pythonVersion + '%2B' + pythonRelease, target.python, 'install_only.tar.gz'].join('-');
const archiveUrl = 'https://github.com/astral-sh/python-build-standalone/releases/download/' + pythonRelease + '/' + archiveName;
const wheelName = 'litellm-' + litellmVersion + '-cp310-abi3-' + target.wheelTag + '.whl';
const requirement = 'litellm[proxy] @ https://files.pythonhosted.org/packages/' + target.wheel + '/' + wheelName + '#sha256=' + target.wheelSha256;

if (lstatSync(runtime, { throwIfNoEntry: false })) assertBundlePath(runtime);
if (!isPrepared()) {
  const stage = mkdtempSync(join(bundle, 'llm-stage-'));
  try {
    const archive = join(stage, 'python.tar.gz');
    console.log('Preparing LiteLLM ' + litellmVersion + ' with CPython ' + pythonVersion + ' for ' + targetName);
    const response = await fetch(archiveUrl, { signal: AbortSignal.timeout(180_000) });
    if (!response.ok || !response.body) throw new Error('Could not download bundled CPython (HTTP ' + response.status + ')');
    await pipeline(Readable.fromWeb(response.body), createWriteStream(archive, { flags: 'wx' }));

    const hash = createHash('sha256');
    for await (const chunk of createReadStream(archive)) hash.update(chunk);
    if (hash.digest('hex') !== target.sha256) throw new Error('Bundled CPython archive did not match its SHA-256 digest');

    // A drive-letter colon in an archive path looks like a remote host to GNU tar.
    run('tar', ['-xzf', basename(archive)], stage);
    const stagedRuntime = join(stage, 'python');
    // Electron Packager can turn relative links into paths outside the finished app.
    materializeRuntimeLinks(stagedRuntime);
    const python = join(stagedRuntime, pythonPath);
    run(python, [
      '-I', '-B', '-m', 'pip', '--isolated', 'install', '--quiet', '--disable-pip-version-check',
      '--no-compile', '--only-binary=:all:', '--index-url', 'https://pypi.org/simple', requirement,
    ]);
    run(python, ['-I', '-B', '-m', 'pip', '--isolated', 'check']);
    const sitePackages = process.platform === 'win32'
      ? join(stagedRuntime, 'Lib', 'site-packages')
      : join(stagedRuntime, 'lib', 'python' + pythonVersion.slice(0, pythonVersion.lastIndexOf('.')), 'site-packages');
    // Reuse the bytecode after Electron repackages the tree with different timestamps.
    run(python, [
      '-I', '-B', '-m', 'compileall', '-q', '-j', '4',
      '--invalidation-mode', 'unchecked-hash', '-s', stagedRuntime, sitePackages,
    ]);
    writeFileSync(join(stagedRuntime, stamp), manifest);

    if (!isPrepared()) {
      if (lstatSync(runtime, { throwIfNoEntry: false })) removeBundleDirectory(runtime);
      try {
        renameSync(stagedRuntime, runtime);
      } catch (error) {
        if (!isPrepared()) throw error;
      }
    }
  } finally {
    removeBundleDirectory(stage);
  }
}

const bridge = join(runtime, 'bridge.py');
const bridgeContents = readFileSync(bridgeSource);
if (!existsSync(bridge) || !readFileSync(bridge).equals(bridgeContents)) {
  const stage = mkdtempSync(join(bundle, 'llm-bridge-'));
  try {
    const stagedBridge = join(stage, 'bridge.py');
    writeFileSync(stagedBridge, bridgeContents);
    renameSync(stagedBridge, bridge);
  } finally {
    removeBundleDirectory(stage);
  }
}

function isPrepared() {
  const manifestPath = join(runtime, stamp);
  return lstatSync(join(runtime, pythonPath), { throwIfNoEntry: false })?.isFile()
    && existsSync(manifestPath)
    && readFileSync(manifestPath, 'utf8') === manifest;
}

function materializeRuntimeLinks(root) {
  for (const entry of readdirSync(root, { recursive: true, withFileTypes: true })) {
    if (!entry.isSymbolicLink()) continue;
    const path = join(entry.parentPath, entry.name);
    const target = realpathSync(path);
    const targetFromRoot = relative(root, target);
    if (isAbsolute(targetFromRoot) || targetFromRoot === '..' || targetFromRoot.startsWith('..' + sep)
        || !statSync(target).isFile()) {
      throw new Error('Unexpected link in the bundled Python tree: ' + relative(root, path));
    }
    unlinkSync(path);
    copyFileSync(target, path);
  }
}

function assertBundlePath(path) {
  if (realpathSync(path) !== path) throw new Error('Bundle path must stay within desktop/.bundle: ' + path);
}

function removeBundleDirectory(path) {
  assertBundlePath(path);
  rmSync(path, { recursive: true, force: true, maxRetries: 3 });
}

function run(command, args, cwd) {
  const result = spawnSync(command, args, { cwd, stdio: 'inherit', windowsHide: true });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(command + ' exited with code ' + result.status);
}
