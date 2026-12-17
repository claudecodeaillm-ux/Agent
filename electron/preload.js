// 모노드피 리눅스(Electron) 프리로드: 플랫폼 정보 + 브라우저 조종 API 노출
const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("monoDesktop", {
  isElectron: true,
  platform: process.platform,
  arch: process.arch,
  versions: {
    electron: process.versions.electron,
    chrome: process.versions.chrome,
    node: process.versions.node,
  },
  // 에이전트 가상 브라우저 조종 (자세한 인터페이스는 README.md)
  browser: {
    open: (url) => ipcRenderer.invoke("browser:open", url),
    setBounds: (bounds) => ipcRenderer.invoke("browser:setBounds", bounds),
    hide: () => ipcRenderer.invoke("browser:hide"),
    close: () => ipcRenderer.invoke("browser:close"),
    back: () => ipcRenderer.invoke("browser:back"),
    forward: () => ipcRenderer.invoke("browser:forward"),
    reload: () => ipcRenderer.invoke("browser:reload"),
    state: () => ipcRenderer.invoke("browser:state"),
    click: (target) => ipcRenderer.invoke("browser:click", target),
    type: (options) => ipcRenderer.invoke("browser:type", options),
    scroll: (options) => ipcRenderer.invoke("browser:scroll", options),
    read: () => ipcRenderer.invoke("browser:read"),
    screenshot: () => ipcRenderer.invoke("browser:screenshot"),
    onNavigation: (callback) => {
      const listener = (_event, state) => callback(state);
      ipcRenderer.on("browser:navigation", listener);
      return () => ipcRenderer.removeListener("browser:navigation", listener);
    },
  },
});
