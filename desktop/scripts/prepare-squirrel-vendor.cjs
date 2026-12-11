const { createHash } = require('node:crypto');
const { cp, mkdir, mkdtemp, readFile, realpath, rename, rm, writeFile } = require('node:fs/promises');
const { createRequire } = require('node:module');
const { dirname, join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');

const nugetVersion = '8.0.1';
const nugetUrl = `https://dist.nuget.org/win-x86-commandline/v${nugetVersion}/nuget.exe`;
const nugetSha256 = '9d5477e6945035f9200391f20e42446590f8eab173a0fef5dd34c00e6f2e67b7';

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

async function downloadNuget() {
  for (let attempt = 1; ; attempt++) {
    try {
      const response = await fetch(nugetUrl, { signal: AbortSignal.timeout(120_000) });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      return Buffer.from(await response.arrayBuffer());
    } catch (error) {
      if (attempt === 3) {
        const detail = error.cause?.message ?? error.message;
        throw new Error(`Could not download NuGet ${nugetVersion} from ${nugetUrl}: ${detail}`, { cause: error });
      }
      await delay(attempt * 1_000);
    }
  }
}

async function prepareSquirrelVendor() {
  const requireFromMaker = createRequire(require.resolve('@electron-forge/maker-squirrel'));
  const installerPackage = requireFromMaker.resolve('electron-winstaller/package.json');
  const { version } = requireFromMaker(installerPackage);
  const originalVendor = join(dirname(installerPackage), 'vendor');
  const bundle = join(await realpath(join(__dirname, '..')), '.bundle');
  const vendor = join(bundle, `squirrel-${version}-nuget-${nugetVersion}`);
  await mkdir(bundle, { recursive: true });
  if (await realpath(bundle) !== bundle) throw new Error('The bundle directory must stay inside desktop.');
  if (await hasVerifiedNuget(vendor)) return vendor;

  // Squirrel's bundled NuGet 2.8 is slow when packing the embedded Python runtime.
  console.log(`Downloading NuGet ${nugetVersion} for the Windows installer`);
  const executable = await downloadNuget();
  verifyNuget(executable, nugetUrl);

  const staging = await mkdtemp(join(bundle, '.squirrel-'));
  try {
    const originalNuget = join(originalVendor, 'nuget.exe');
    await cp(originalVendor, staging, { recursive: true, filter: (source) => source !== originalNuget });
    await writeFile(join(staging, 'nuget.exe'), executable, { flag: 'wx' });
    await rename(staging, vendor).catch(async (error) => {
      if (!(await hasVerifiedNuget(vendor))) throw error;
    });
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
  return vendor;
}

module.exports = { prepareSquirrelVendor };
