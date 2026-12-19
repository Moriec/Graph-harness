const { execFile } = require('node:child_process');
const { createHash } = require('node:crypto');
const { cp, mkdir, mkdtemp, readFile, realpath, rename, rm, writeFile } = require('node:fs/promises');
const { createRequire } = require('node:module');
const { dirname, join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { promisify } = require('node:util');

const nugetVersion = '8.0.1';
const nugetUrl = `https://dist.nuget.org/win-x86-commandline/v${nugetVersion}/nuget.exe`;
const nugetSha256 = '9d5477e6945035f9200391f20e42446590f8eab173a0fef5dd34c00e6f2e67b7';
const cecilVersion = '0.11.6';
const cecilUrl = `https://api.nuget.org/v3-flatcontainer/mono.cecil/${cecilVersion}/mono.cecil.${cecilVersion}.nupkg`;
const cecilSha256 = 'd2a23832aaa948ba9a01acc42b5726e34c5f995958f1b30d45c0e7c70b3a72d5';
const splashSource = join(__dirname, 'squirrel-splash', 'PatchSplash.cs');
const splashLayout = join(__dirname, 'squirrel-splash', 'Splash.xaml');
const run = promisify(execFile);

function verifyNuget(executable, source) {
  if (createHash('sha256').update(executable).digest('hex') !== nugetSha256) {
    throw new Error(`NuGet ${nugetVersion} SHA-256 mismatch: ${source}`);
  }
}

async function hasVerifiedNuget(vendor) {
  const executable = join(vendor, 'nuget.exe');
  try {
    verifyNuget(await readFile(executable), executable);
    return true;
  } catch (error) {
    if (error.code === 'ENOENT') return false;
    throw error;
  }
}

async function download(url, label) {
  for (let attempt = 1; ; attempt++) {
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(120_000) });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      return Buffer.from(await response.arrayBuffer());
    } catch (error) {
      if (attempt === 3) {
        const detail = error.cause?.message ?? error.message;
        throw new Error(`Could not download ${label} from ${url}: ${detail}`, { cause: error });
      }
      await delay(attempt * 1_000);
    }
  }
}

async function addNativeSplash(staging) {
  const build = await mkdtemp(join(staging, '.splash-'));
  try {
    const archive = join(build, 'mono.cecil.nupkg');
    const dependency = await download(cecilUrl, `Mono.Cecil ${cecilVersion}`);
    if (createHash('sha256').update(dependency).digest('hex') !== cecilSha256) {
      throw new Error(`Mono.Cecil ${cecilVersion} SHA-256 mismatch.`);
    }
    await writeFile(archive, dependency);
    const libraries = ['Mono.Cecil.dll', 'Mono.Cecil.Rocks.dll'];
    await run('tar.exe', ['-xf', archive, '-C', build, ...libraries.map((name) => `lib/net40/${name}`)], { windowsHide: true });

    const framework = join(process.env.SystemRoot, 'Microsoft.NET', 'Framework64', 'v4.0.30319');
    const compiler = join(framework, 'csc.exe');
    const dependencies = join(build, 'lib', 'net40');
    const patcher = join(dependencies, 'PatchSplash.exe');
    const wpf = ['PresentationCore.dll', 'PresentationFramework.dll', 'WindowsBase.dll'];
    const references = [
      ...libraries.map((name) => join(dependencies, name)),
      ...wpf.map((name) => join(framework, 'WPF', name)),
      join(framework, 'System.Xaml.dll'),
    ];
    await run(compiler, [
      '/nologo', `/out:${patcher}`, ...references.map((path) => `/reference:${path}`), splashSource,
    ], { windowsHide: true });

    const updater = join(staging, 'Squirrel.exe');
    const patched = join(build, 'Squirrel.exe');
    await run(patcher, [updater, splashLayout, patched], { windowsHide: true });
    await rename(patched, updater);
  } finally {
    await rm(build, { recursive: true, force: true });
  }
}

async function prepareSquirrelVendor() {
  const requireFromMaker = createRequire(require.resolve('@electron-forge/maker-squirrel'));
  const installerPackage = requireFromMaker.resolve('electron-winstaller/package.json');
  const { version } = requireFromMaker(installerPackage);
  const originalVendor = join(dirname(installerPackage), 'vendor');
  const bundle = join(await realpath(join(__dirname, '..')), '.bundle');
  const originalCache = join(bundle, `squirrel-${version}-nuget-${nugetVersion}`);
  const splashHash = createHash('sha256')
    .update(cecilSha256)
    .update(await readFile(splashSource))
    .update(await readFile(splashLayout))
    .digest('hex').slice(0, 16);
  const vendor = `${originalCache}-splash-${splashHash}`;
  await mkdir(bundle, { recursive: true });
  if (await realpath(bundle) !== bundle) throw new Error('The bundle directory must stay inside desktop.');
  if (await hasVerifiedNuget(vendor)) return vendor;

  // Squirrel's bundled NuGet 2.8 is slow when packing the embedded Python runtime.
  const executable = await hasVerifiedNuget(originalCache)
    ? await readFile(join(originalCache, 'nuget.exe'))
    : await download(nugetUrl, `NuGet ${nugetVersion}`);
  verifyNuget(executable, nugetUrl);

  const staging = await mkdtemp(join(bundle, '.squirrel-'));
  try {
    const originalNuget = join(originalVendor, 'nuget.exe');
    await cp(originalVendor, staging, { recursive: true, filter: (source) => source !== originalNuget });
    await writeFile(join(staging, 'nuget.exe'), executable, { flag: 'wx' });
    await addNativeSplash(staging);
    await rename(staging, vendor).catch(async (error) => {
      if (!(await hasVerifiedNuget(vendor))) throw error;
    });
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
  return vendor;
}

module.exports = { prepareSquirrelVendor };
