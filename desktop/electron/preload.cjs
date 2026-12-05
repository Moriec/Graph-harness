const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('harness', {
  getBackendHealth: () => ipcRenderer.invoke('backend:health'),
  getLlmSettings: () => ipcRenderer.invoke('llm:settings'),
  addOpenAiConnection: (input) => ipcRenderer.invoke('llm:add-openai-connection', input),
  addApiKeyConnection: (input) => ipcRenderer.invoke('llm:add-api-key-connection', input),
  openChatGptDevicePage: () => ipcRenderer.invoke('llm:open-chatgpt-device-page'),
  removeLlmConnection: (id) => ipcRenderer.invoke('llm:remove-connection', id),
  startChatGptSignIn: () => ipcRenderer.invoke('llm:start-chatgpt-sign-in'),
  cancelChatGptSignIn: () => ipcRenderer.invoke('llm:cancel-chatgpt-sign-in'),
  forgetChatGptRegistration: () => ipcRenderer.invoke('llm:forget-chatgpt-registration'),
  listLlmModels: (id) => ipcRenderer.invoke('llm:list-models', id),
  saveLlmRole: (id, input) => ipcRenderer.invoke('llm:save-role', id, input),
  deleteLlmRole: (id) => ipcRenderer.invoke('llm:delete-role', id),
  respondAsLlmRole: (id, input) => ipcRenderer.invoke('llm:respond-as-role', id, input),
  testLlmRole: (id) => ipcRenderer.invoke('llm:test-role', id),
});
