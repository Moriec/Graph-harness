const { randomBytes } = require('node:crypto');
const { lstat, mkdir, readFile, writeFile } = require('node:fs/promises');
const { resolve } = require('node:path');

const SESSION_NOTICE = 'Настройки LLM и подключения действуют до выхода из приложения.';

function sessionOnly(reason) {
  return { env: {}, message: `${reason} ${SESSION_NOTICE}` };
}

async function readIfPresent(path) {
  try {
    return await readFile(path);
  } catch (error) {
    if (error.code === 'ENOENT') return null;
    throw error;
  }
}

async function fileExists(path) {
  try {
    await lstat(path);
    return true;
  } catch (error) {
    if (error.code === 'ENOENT') return false;
    throw error;
  }
}

async function prepareLlmStorage({ safeStorage, userDataPath, platform = process.platform }) {
  const keyPath = resolve(userDataPath, 'llm-master-key.bin');
  const vaultPath = resolve(userDataPath, 'llm-vault.json');

  try {
    // On Electron 45 only the synchronous Linux API identifies the selected key provider.
    const linux = platform === 'linux';
    const available = linux
      ? ['gnome_libsecret', 'kwallet', 'kwallet5', 'kwallet6']
        .includes(safeStorage.getSelectedStorageBackend()) && safeStorage.isEncryptionAvailable()
      : await safeStorage.isAsyncEncryptionAvailable();
    if (!available) return sessionOnly('Защищённое хранилище учётных данных ОС недоступно.');

    const encrypted = await readIfPresent(keyPath);
    let key;
    if (encrypted === null) {
      if (await fileExists(vaultPath)) {
        return sessionOnly('Файл ключа для сохранённых настроек LLM отсутствует.');
      }
      key = randomBytes(32).toString('base64url');
      const sealed = linux ? safeStorage.encryptString(key) : await safeStorage.encryptStringAsync(key);
      await mkdir(userDataPath, { recursive: true, mode: 0o700 });
      await writeFile(keyPath, sealed, { flag: 'wx', mode: 0o600, flush: true });
    } else {
      key = linux ? safeStorage.decryptString(encrypted)
        : (await safeStorage.decryptStringAsync(encrypted)).result;
      if (!/^[A-Za-z0-9_-]{43}$/.test(key)
          || Buffer.from(key, 'base64url').toString('base64url') !== key) {
        return sessionOnly('Не удалось расшифровать ключ сохранённых настроек LLM.');
      }
    }

    return {
      env: { HARNESS_LLM_STORAGE_KEY: key, HARNESS_LLM_STORAGE_FILE: vaultPath },
      message: null,
    };
  } catch {
    return sessionOnly('Не удалось открыть защищённое хранилище LLM.');
  }
}

module.exports = { prepareLlmStorage };
