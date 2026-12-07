const { access, open, readFile, rename, rm, writeFile } = require('node:fs/promises');
const { constants } = require('node:fs');
const { randomUUID } = require('node:crypto');
const { join } = require('node:path');
const { SignInError } = require('./calendar-oauth.cjs');

const invalid = 'Выберите JSON OAuth-клиента Google типа Desktop app.';
const locked = 'Защищённое хранилище ОС для клиента Google недоступно.';

function clientConfig(clientId, clientSecret) {
  if (typeof clientId !== 'string' || !/^[a-zA-Z0-9._-]{1,256}\.apps\.googleusercontent\.com$/.test(clientId)
      || typeof clientSecret !== 'string' || !/^[!-~]{1,512}$/.test(clientSecret)) throw new SignInError(invalid);
  return { clientId, clientSecret };
}

async function installedFile(path) {
  let file;
  try {
    file = await open(path, constants.O_RDONLY | constants.O_NONBLOCK);
    const stat = await file.stat();
    if (!stat.isFile() || stat.size > 64 * 1024) throw Error();
    const { installed } = JSON.parse(await file.readFile('utf8'));
    return clientConfig(installed?.client_id, installed?.client_secret);
  } catch {
    throw new SignInError(invalid);
  } finally {
    await file?.close();
  }
}

async function exists(path) {
  if (!path) return false;
  try {
    await access(path);
    return true;
  } catch (error) {
    if (error.code === 'ENOENT') return false;
    throw new SignInError(locked);
  }
}

function calendarClientStore({ userDataPath, overridePath, packagedPath, selectFile, safeStorage, platform = process.platform }) {
  const saved = join(userDataPath, 'google-calendar-client.bin');
  const linux = platform === 'linux';
  async function checkProtection() {
    const available = linux ? safeStorage.isEncryptionAvailable() &&
      ['gnome_libsecret', 'kwallet', 'kwallet5', 'kwallet6'].includes(safeStorage.getSelectedStorageBackend())
      : await safeStorage.isAsyncEncryptionAvailable();
    if (!available) throw new SignInError(locked);
  }

  return {
    async configured() {
      return overridePath ? exists(overridePath) : await exists(packagedPath) || await exists(saved);
    },
    async load() {
      if (overridePath) return installedFile(overridePath);
      if (await exists(packagedPath)) return installedFile(packagedPath);
      if (!await exists(saved)) return null;
      try {
        await checkProtection();
        const sealed = await readFile(saved);
        const text = linux ? safeStorage.decryptString(sealed) : (await safeStorage.decryptStringAsync(sealed)).result;
        const config = JSON.parse(text);
        return clientConfig(config.clientId, config.clientSecret);
      } catch {
        throw new SignInError(locked);
      }
    },
    async choose() {
      const file = await selectFile();
      if (!file) return null;
      await checkProtection();
      return installedFile(file);
    },
    async remember(config) {
      const temp = saved + '.' + randomUUID();
      try {
        await checkProtection();
        const text = JSON.stringify(clientConfig(config.clientId, config.clientSecret));
        const sealed = linux ? safeStorage.encryptString(text) : await safeStorage.encryptStringAsync(text);
        await writeFile(temp, sealed, { mode: 0o600, flag: 'wx', flush: true });
        await rename(temp, saved);
      } catch {
        throw new SignInError(locked);
      } finally {
        await rm(temp, { force: true });
      }
    },
  };
}

module.exports = { calendarClientStore };
