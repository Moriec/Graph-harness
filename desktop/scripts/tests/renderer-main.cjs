const { windowChrome, installWindowMenu } = require('../../electron/window-chrome.cjs');
const { app, Menu, BrowserWindow } = require('electron');
app.whenReady().then(() => {
  const window = new BrowserWindow({
    ...windowChrome,
    width: 1440,
    height: 900,
    useContentSize: true,
    autoHideMenuBar: true,
    webPreferences: { sandbox: true, contextIsolation: true },
  });
  installWindowMenu(window, Menu);
  return window.loadURL('about:blank');
});
