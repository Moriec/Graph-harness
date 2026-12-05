const { join } = require('node:path');

module.exports = {
  packagerConfig: {
    asar: true,
    executableName: 'graph-harness',
    extraResource: [
      join(__dirname, '.bundle', 'harness-backend.jar'),
      join(__dirname, '.bundle', 'runtime'),
      join(__dirname, '.bundle', 'llm-runtime'),
    ],
    ignore: [/^\/\.bundle(\/|$)/, /^\/src(\/|$)/, /^\/scripts(\/|$)/, /^\/litellm(\/|$)/],
  },
  makers: [
    {
      name: '@electron-forge/maker-squirrel',
      platforms: ['win32'],
      config: { name: 'graph_harness', setupExe: 'GraphHarnessSetup.exe' },
    },
    { name: '@electron-forge/maker-dmg', platforms: ['darwin'] },
  ],
};
