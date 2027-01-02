"use strict";
const { contextBridge, ipcRenderer, webFrame } = require("electron");

// The initial Clerk navigation, child windows and embedded content have no bridge.
if (
  process.isMainFrame &&
  process.argv.includes("--okou-origin=" + location.origin)
) {
  // Do not paint until the main process verifies frame, account and workspace.
  const cover = webFrame.insertCSS("html { display: none !important }", {
    cssOrigin: "user",
  });
  document.addEventListener(
    "error",
    ({ target }) => {
      if (
        target instanceof HTMLScriptElement &&
        target.type === "module" &&
        !target.async
      )
        ipcRenderer.send("approval:failed", "load");
    },
    true,
  );

  contextBridge.exposeInMainWorld("okouDesktop", {
    usePreviewGateway: process.argv.includes("--okou-preview-gateway"),
    verify: async (userId, orgId) => {
      const verified = await ipcRenderer.invoke(
        "approval:verify",
        userId,
        orgId,
      );
      if (verified) webFrame.removeInsertedCSS(cover);
      return verified;
    },
    failed: (reason) => ipcRenderer.send("approval:failed", reason),
    manageAccount: () => {},
    onRefreshCheck: () => () => {},
  });

  contextBridge.exposeInMainWorld("okouDesktopApproval", {
    dismiss: () => ipcRenderer.send("approval:dismiss"),
    settled: (actionId) => ipcRenderer.send("approval:settled", actionId),
    openThread: (threadId) => ipcRenderer.send("approval:open-thread", threadId),
  });
}
