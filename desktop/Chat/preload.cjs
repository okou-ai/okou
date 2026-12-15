"use strict";
const { contextBridge, ipcRenderer } = require("electron");

if (process.isMainFrame) {
  contextBridge.exposeInMainWorld("okouDesktop", {
    start: () => ipcRenderer.invoke("chat:start"),
    ready: () => ipcRenderer.send("chat:ready"),
    openThisMac: () => ipcRenderer.send("chat:controls"),
    signOut: () => ipcRenderer.send("chat:signOut"),
    switchWorkspace: () => ipcRenderer.send("chat:workspace"),
    failed: () => ipcRenderer.send("chat:failed"),
    safeToRefresh: (safe) => ipcRenderer.send("chat:idle", safe === true),
    onSignOut: (callback) => {
      ipcRenderer.once("chat:stop", async () => {
        try {
          await callback();
        } finally {
          ipcRenderer.send("chat:stopped");
        }
      });
    },
  });
}
