const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('harness', {
  getServiceTarget: () => ipcRenderer.invoke('backend:target'),
  selectService: (input) => ipcRenderer.invoke('backend:select', input),
  listKernelProjects: (targetId) => ipcRenderer.invoke('kernel:projects', targetId),
  openKernelProject: (targetId, directory) => ipcRenderer.invoke('kernel:open', targetId, directory),
  getKernelMessages: (targetId, id, sessionId) => ipcRenderer.invoke('kernel:messages', targetId, id, sessionId),
  getKernelSnapshot: (targetId, id) => ipcRenderer.invoke('kernel:snapshot', targetId, id),
  getKernelChanges: (targetId, id, cursor) => ipcRenderer.invoke('kernel:changes', targetId, id, cursor),
  startKernelRun: (targetId, id, commandId, goal) => ipcRenderer.invoke('kernel:start-run', targetId, id, commandId, goal),
  getBackendHealth: () => ipcRenderer.invoke('backend:health'),
  forTarget: (targetId) => ({
    addApiKeyConnection: (input) => ipcRenderer.invoke('llm:add-api-key-connection', targetId, input),
    openChatGptDevicePage: () => ipcRenderer.invoke('llm:open-chatgpt-device-page', targetId),
    getLlmSettings: () => ipcRenderer.invoke('llm:settings', targetId),
    addOpenAiConnection: (input) => ipcRenderer.invoke('llm:add-openai-connection', targetId, input),
    removeLlmConnection: (id) => ipcRenderer.invoke('llm:remove-connection', targetId, id),
    startChatGptSignIn: () => ipcRenderer.invoke('llm:start-chatgpt-sign-in', targetId),
    cancelChatGptSignIn: () => ipcRenderer.invoke('llm:cancel-chatgpt-sign-in', targetId),
    forgetChatGptRegistration: () => ipcRenderer.invoke('llm:forget-chatgpt-registration', targetId),
    listLlmModels: (id) => ipcRenderer.invoke('llm:list-models', targetId, id),
    saveLlmRole: (id, input) => ipcRenderer.invoke('llm:save-role', targetId, id, input),
    deleteLlmRole: (id) => ipcRenderer.invoke('llm:delete-role', targetId, id),
    respondAsLlmRole: (id, input) => ipcRenderer.invoke('llm:respond-as-role', targetId, id, input),
    testLlmRole: (id) => ipcRenderer.invoke('llm:test-role', targetId, id),
  }),
});
