"use strict";
const { contextBridge, ipcRenderer } = require("electron");

// The initial Clerk navigation, child windows and embedded content have no bridge.
if (
  process.isMainFrame &&
  process.argv.includes("--okou-origin=" + location.origin)
) {
  let composing = false;
  const checks = new Set();
  let computer;
  const listeners = new Set();
  ipcRenderer.on("chat:computer", (_, state) => {
    computer = state;
    for (const listener of listeners) listener(state);
  });
  ipcRenderer.on("chat:home", () => {
    if (location.pathname === "/") return;
    // Let the app router leave the current page without reloading the document.
    history.pushState({}, "", "/");
    window.dispatchEvent(
      new PopStateEvent("popstate", { state: history.state }),
    );
  });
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

  ipcRenderer.on("chat:check", async (_, id, manual) => {
    const [check] = checks;
    let safe = false;
    try {
      const idle = check ? await check() : manual;
      safe =
        idle === true &&
        (!check || (checks.size === 1 && checks.has(check))) &&
        navigator.onLine &&
        !composing &&
        !document.querySelector(
          '[role="dialog"], [aria-modal="true"], [role="alertdialog"]',
        ) &&
        !Array.from(document.querySelectorAll("audio, video")).some(
          (media) => !media.paused && !media.muted,
        );
    } catch {
      // Unmounted editors can cancel a pending check.
      safe = false;
    } finally {
      ipcRenderer.send("chat:idle", id, safe);
    }
  });

  contextBridge.exposeInMainWorld("okouDesktop", {
    usePreviewGateway: process.argv.includes("--okou-preview-gateway"),
    verify: (userId, orgId) =>
      ipcRenderer.invoke(
        "chat:verify",
        userId,
        orgId,
        document.querySelector('meta[name="okou-app-version"]')?.content,
      ),
    failed: () => ipcRenderer.send("chat:failed"),
    manageAccount: () => ipcRenderer.send("chat:open", "settings"),
    computer: {
      open: (action, connectionId) =>
        ipcRenderer.send("chat:open", action, connectionId),
      subscribe: (onChange, onThread) => {
        const thread = (_, id) => onThread(id);
        ipcRenderer.on("chat:thread", thread);
        listeners.add(onChange);
        if (computer) onChange(computer);
        return () => {
          ipcRenderer.off("chat:thread", thread);
          listeners.delete(onChange);
        };
      },
    },
    onRefreshCheck: (check) => {
      checks.add(check);
      return () => {
        checks.delete(check);
      };
    },
  });
}
