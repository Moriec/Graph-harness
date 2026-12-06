const { open } = require('node:fs/promises');

async function tokenFromFile(path) {
  let file;
  try {
    file = await open(path, 'r');
    const info = await file.stat();
    if (!info.isFile() || info.size > 4096) throw Error();
    const data = Buffer.alloc(4097);
    const { bytesRead } = await file.read(data);
    const token = data.toString('utf8', 0, bytesRead).trim();
    if (bytesRead > 4096 || !/^\d+:[A-Za-z0-9_-]+$/.test(token)) throw Error();
    return token;
  } catch {
    throw Error('Выберите текстовый файл, содержащий только токен бота.');
  } finally {
    await file?.close();
  }
}

function registerTelegramHandlers(handle, router, chooseFile) {
  handle('telegram:status', id => router.invokeKernel(id, 'telegramStatus'));
  handle('telegram:bind', id => router.invokeKernel(id, 'createTelegramBinding'));
  handle('telegram:configure', (id, token) => router.invokeKernel(id, 'configureTelegram', token));
  handle('telegram:preview-replacement', (id, token) => router.invokeKernel(id, 'previewTelegramReplacement', token));
  handle('telegram:confirm-replacement', (id, handle) => router.invokeKernel(id, 'confirmTelegramReplacement', handle));
  handle('telegram:configure-file', id => fromFile(id, 'configureTelegram'));
  handle('telegram:preview-replacement-file', id => fromFile(id, 'previewTelegramReplacement'));

  async function fromFile(id, method) {
    const target = router.target();
    if (target.id !== id || target.needsToken) throw Error('Сначала подключитесь к выбранной службе.');
    const path = await chooseFile(target);
    if (!path) return null;
    if (router.target().id !== id) throw Error('Выбранная служба изменилась.');
    const token = await tokenFromFile(path);
    return router.invokeKernel(id, method, token);
  }
}

module.exports = { registerTelegramHandlers };
