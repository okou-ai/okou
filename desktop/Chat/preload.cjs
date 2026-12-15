"use strict";
const { contextBridge, ipcRenderer } = require("electron");

if (process.isMainFrame) {
  let composing = false;
  const checks = new Set();
  window.addEventListener(
    "compositionstart",
    () => {
      composing = true;
    },
    true,
  );
  window.addEventListener(
    "compositionend",
    () => {
      composing = false;
    },
    true,
  );

  ipcRenderer.on("chat:check", async (_, id) => {
    // A missing or ambiguous composer, an unmount, or a rejected check must
    // leave the current page in place. Never pass IPC events to remote code.
    const [check] = checks;
    let safe = false;
    try {
      safe =
        checks.size === 1 &&
        (await check()) === true &&
        checks.size === 1 &&
        checks.has(check) &&
        navigator.onLine &&
        !composing &&
        !document.querySelector(
          '[role="dialog"], [aria-modal="true"], [role="alertdialog"]',
        ) &&
        !Array.from(document.querySelectorAll("audio, video")).some(
          (media) => !media.paused && !media.muted,
        );
    } catch {
      // Unmounted composers reject pending reads.
      safe = false;
    } finally {
      ipcRenderer.send("chat:idle", id, safe);
    }
  });

  contextBridge.exposeInMainWorld("okouDesktop", {
    start: () => ipcRenderer.invoke("chat:start"),
    ready: (sessionId) => {
      const script = Array.from(document.scripts)
        .map((item) => item.src)
        .find((url) => /\/index-[\w-]+\.js$/.test(url));
      ipcRenderer.send("chat:ready", script, sessionId);
    },
    openThisMac: () => ipcRenderer.send("chat:controls"),
    signOut: () => ipcRenderer.send("chat:signOut"),
    switchWorkspace: () => ipcRenderer.send("chat:workspace"),
    failed: () => ipcRenderer.send("chat:failed"),
    onRefreshCheck: (check) => {
      checks.add(check);
      return () => {
        checks.delete(check);
      };
    },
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
