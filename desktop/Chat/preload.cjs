"use strict";
const { contextBridge, ipcRenderer, webFrame } = require("electron");

// Only the local retry document can send this action. It has no Web API.
if (process.isMainFrame && location.protocol === "data:") {
  window.addEventListener("click", (event) => {
    if (event.isTrusted && event.target instanceof HTMLButtonElement)
      ipcRenderer.send("chat:retry");
  });
}

// The initial Clerk navigation, child windows and embedded content have no bridge.
if (
  process.isMainFrame &&
  process.argv.includes("--okou-origin=" + location.origin)
) {
  // A visible window survives a refresh. Do not paint the new document
  // until the main process has checked its frame, account and workspace.
  const cover = webFrame.insertCSS("html { display: none !important }", {
    cssOrigin: "user",
  });
  // A missing entry module still counts as a successful HTML navigation.
  document.addEventListener(
    "error",
    ({ target }) => {
      if (
        target instanceof HTMLScriptElement &&
        target.type === "module" &&
        !target.async
      )
        ipcRenderer.send("chat:failed", "load");
    },
    true,
  );
  // Only a real context click in this frame can request one native popup.
  let contextClick;
  let settingsClick;
  // A menu item can synthesize a click during keyboard or drag selection.
  // Pin the exact command to that input before page handlers run.
  let accountPress;
  const rememberAccountPress = (event) => {
    if (!event.isTrusted) return;
    if (event.type === "mouseup" && event.button !== 0) return;
    if (
      event.type.startsWith("key") &&
      event.key !== "Enter" &&
      event.key !== " "
    )
      return;
    const item = event.target.closest?.('[role="menuitem"][data-mac-account]');
    if (item) {
      accountPress = {
        event: new WeakRef(event),
        target: item.dataset.macAccount,
      };
    }
  };
  for (const type of ["click", "keydown", "keyup", "mouseup"]) {
    window.addEventListener(type, rememberAccountPress, true);
  }
  window.addEventListener(
    "click",
    (event) => {
      if (!event.isTrusted) return;
      // Only the isolated preload can send this IPC. Capture the original
      // destination before page handlers run, including clicks on child icons.
      const link = event.target.closest?.("a[data-mac-app-link]");
      if (link && event.button === 0 && !event.defaultPrevented) {
        event.preventDefault();
        ipcRenderer.send("chat:app-link", link.getAttribute("href"));
      }
      // Pin the action and profile before page handlers run. Consume this
      // click once, while it is still being dispatched.
      const control = event.target.closest?.("button[data-mac-setting]");
      settingsClick = {
        event: new WeakRef(event),
        action: control?.dataset.macSetting,
        profileId: control?.dataset.macProfile,
      };
    },
    true,
  );
  window.addEventListener(
    "contextmenu",
    (event) => {
      if (event.isTrusted) contextClick = new WeakRef(event);
    },
    true,
  );
  // Reserve the native controls even on pages without a navigation rail.
  // Electron clears the inset when macOS takes over the controls in fullscreen.
  window.addEventListener("DOMContentLoaded", () => {
    const root = document.documentElement;
    root.dataset.macTitlebar = "";
    root.style.setProperty("--sat", "env(titlebar-area-height, 0px)");
  });
  let composing = false;
  const checks = new Set();
  // A window created with show:false can initially report a visible document.
  let windowVisible = false;
  const visibilityListeners = new Set();
  ipcRenderer.on("chat:visibility", (_, visible) => {
    if (windowVisible === visible) return;
    windowVisible = visible;
    for (const listener of visibilityListeners) listener(visible);
  });
  let computer;
  const listeners = new Set();
  // A cold start can receive the menu command before the first device snapshot
  // or the app subscription. Coalesce repeated requests across that boundary.
  let settings;
  let pendingSettings = false;
  let pendingThread;
  const threadListeners = new Set();
  ipcRenderer.on("chat:thread", (_, id) => {
    if (!threadListeners.size) pendingThread = id;
    for (const listener of threadListeners) listener(id);
  });
  const showSettings = () => {
    if (!computer || !listeners.size) {
      pendingSettings = true;
      return;
    }
    pendingSettings = false;
    if (settings) settings();
    else ipcRenderer.send("chat:open", "settings");
  };
  ipcRenderer.on("chat:settings", showSettings);
  ipcRenderer.on("chat:computer", (_, state) => {
    computer = state;
    for (const listener of listeners) listener(state);
    if (pendingSettings) showSettings();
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

  ipcRenderer.on("chat:check", async (_, id) => {
    const [check] = checks;
    let safe = false;
    try {
      safe =
        !!check &&
        (await check()) === true &&
        checks.size === 1 &&
        checks.has(check) &&
        navigator.onLine &&
        !composing &&
        !document.querySelector(
          ':is([role="dialog"], [aria-modal="true"], [role="alertdialog"]):not([hidden], [hidden] *)',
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

  let menuCommand;
  let newProject = false;
  let canCloseTab = false;
  let chatList = null;
  const menuState = () =>
    ipcRenderer.send(
      "chat:menu-state",
      !!menuCommand,
      chatList,
      newProject,
      canCloseTab,
    );
  ipcRenderer.on("chat:command", (_, action) => menuCommand?.(action));

  contextBridge.exposeInMainWorld("okouDesktop", {
    onWindowVisibilityChange: (listener) => {
      visibilityListeners.add(listener);
      listener(windowVisible);
      return () => visibilityListeners.delete(listener);
    },
    applicationMenu: {
      subscribe: (run, capabilities) => {
        menuCommand = run;
        newProject = capabilities?.newProject === true;
        menuState();
        return () => {
          if (menuCommand !== run) return;
          menuCommand = undefined;
          menuState();
        };
      },
      setChatList: (state) => {
        chatList = state;
        menuState();
      },
      setCanCloseTab: (enabled) => {
        if (canCloseTab === enabled) return;
        canCloseTab = enabled;
        menuState();
      },
    },
    contextMenu: async (actions, file) => {
      if (!contextClick?.deref()?.eventPhase) return;
      contextClick = undefined;
      const result = await ipcRenderer.invoke("chat:menu", actions, file);
      if (!result?.ticket) return result;
      const { action, ticket } = result;
      return {
        action,
        deliver: (data) => ipcRenderer.invoke("chat:deliver", ticket, data),
      };
    },
    usePreviewGateway: process.argv.includes("--okou-preview-gateway"),
    verify: async (userId, orgId) => {
      const verified = await ipcRenderer.invoke(
        "chat:verify",
        userId,
        orgId,
        document.querySelector('meta[name="okou-app-version"]')?.content,
      );
      if (verified) webFrame.removeInsertedCSS(cover);
      return verified;
    },
    failed: (reason) => ipcRenderer.send("chat:failed", reason),
    manageAccount: (action, organizationId) => {
      if (action === undefined) {
        ipcRenderer.send("chat:open", "settings");
        return;
      }
      const target = action === "switchWorkspace" ? organizationId : action;
      if (
        !accountPress?.event.deref()?.eventPhase ||
        accountPress.target !== target
      )
        return;
      accountPress = undefined;
      ipcRenderer.send("chat:account", action, organizationId);
    },
    connector: {
      open: (attemptId, url) =>
        ipcRenderer.invoke("chat:connector", attemptId, url),
      cancel: (attemptId) =>
        ipcRenderer.send("chat:cancel-connector", attemptId),
    },
    computer: {
      applySetting: (request) => {
        if (
          !settingsClick?.event.deref()?.eventPhase ||
          !settingsClick.action ||
          settingsClick.action !== request?.action ||
          settingsClick.profileId !== request.profileId
        )
          return false;
        settingsClick = undefined;
        ipcRenderer.send("chat:setting", request);
        return true;
      },
      open: (action, connectionId, sessionId) => {
        // Only a real click can change a local preference without a native prompt.
        if (action === "keepAwake" || action === "allowSleep") {
          if (!settingsClick?.event.deref()?.eventPhase || settingsClick.action)
            return;
          settingsClick = undefined;
        }
        ipcRenderer.send("chat:open", action, connectionId, sessionId);
      },
      subscribe: (onChange, onThread, onSettings) => {
        threadListeners.add(onThread);
        listeners.add(onChange);
        settings = onSettings;
        if (computer) onChange(computer);
        if (pendingThread) {
          const id = pendingThread;
          pendingThread = undefined;
          onThread(id);
        }
        if (pendingSettings) showSettings();
        return () => {
          threadListeners.delete(onThread);
          if (settings === onSettings) settings = undefined;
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
