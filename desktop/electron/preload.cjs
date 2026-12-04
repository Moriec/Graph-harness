const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('harness', {
  getBackendHealth: () => ipcRenderer.invoke('backend:health'),
});
