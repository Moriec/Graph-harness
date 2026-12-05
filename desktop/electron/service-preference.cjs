const { randomUUID } = require('node:crypto');
const { mkdir, readFile, rename, rm, writeFile } = require('node:fs/promises');
const { join } = require('node:path');

function servicePreference(directory) {
  const path = join(directory, 'service-target.json');
  return {
    async read() {
      try {
        const target = JSON.parse(await readFile(path, 'utf8'));
        return target?.mode === 'local' || target?.mode === 'remote' ? target : { mode: 'remote' };
      } catch (error) {
        if (error.code === 'ENOENT') return null;
        return { mode: 'remote' };
      }
    },
    async write(target) {
      await mkdir(directory, { recursive: true, mode: 0o700 });
      const temporary = join(directory, `service-target-${randomUUID()}.tmp`);
      try {
        await writeFile(temporary, JSON.stringify(target), { flag: 'wx', mode: 0o600 });
        await rename(temporary, path);
      } finally {
        await rm(temporary, { force: true });
      }
    },
  };
}

module.exports = { servicePreference };
