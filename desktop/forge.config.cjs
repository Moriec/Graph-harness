const { existsSync } = require('node:fs');
const { join } = require('node:path');
const { prepareSquirrelVendor } = require('./scripts/prepare-squirrel-vendor.cjs');

const googleClient = join(__dirname, '.bundle', 'google-calendar-desktop-client.json');

module.exports = {
  packagerConfig: {
    asar: true,
    executableName: 'graph-harness',
    extraResource: [
      join(__dirname, '.bundle', 'harness-backend.jar'),
      join(__dirname, '.bundle', 'runtime'),
      join(__dirname, '.bundle', 'llm-runtime'),
      ...(existsSync(googleClient) ? [googleClient] : []),
    ],
    ignore: [
      /^\/\.bundle(\/|$)/, /^\/src(\/|$)/, /^\/scripts(\/|$)/, /^\/litellm(\/|$)/,
      /^\/assets\/installer\.gif$/,
    ],
  },
  makers: [
    {
      name: '@electron-forge/maker-squirrel',
      platforms: ['win32'],
      config: async () => ({
        name: 'graph_harness',
        setupExe: 'GraphHarnessSetup.exe',
        loadingGif: join(__dirname, 'assets', 'installer.gif'),
        ...(process.platform === 'win32' ? { vendorDirectory: await prepareSquirrelVendor() } : {}),
      }),
    },
    { name: '@electron-forge/maker-dmg', platforms: ['darwin'] },
  ],
};
