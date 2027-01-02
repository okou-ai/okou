"use strict";
const { app, BrowserWindow, dialog, screen, shell } = require("electron");
const { installApplicationMenu } = require("./application-menu.cjs");
const { installContextMenu } = require("./context-menu.cjs");
const path = require("node:path");
const {
  accountRequest,
  approvalPopupBounds,
  approvalRequest,
  computerRequest,
  settingRequest,
  connectorHandoff,
  settingsMenuItem,
  configureApprovalNavigation,
  configureNavigation,
  installAppLinks,
  isApprovalActionURL,
  secure,
  internal,
  trustedFrame,
  watchChatPage,
  previewAPI,
  canNavigate,
  canRefresh,
  isNewVersion,
  validId,
} = require("./policy.cjs");

// An offline document with an opaque origin, no script and no chat bridge.
// The destination stays in the main process, never in this document.
const retryPage =
  "data:text/html;charset=utf-8," +
  encodeURIComponent(`<!doctype html>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>Okou</title>
<style>
  :root { color-scheme: light dark; font: 14px system-ui; }
  body { margin: 0; display: grid; place-content: center; height: 100vh;
         text-align: center; -webkit-app-region: drag; }
  h1 { font-size: 18px; margin: 0 0 8px; }
  p { margin: 0 0 20px; opacity: .7; }
  button { justify-self: center; padding: 7px 16px; border: 0; border-radius: 8px;
           color: Canvas; background: CanvasText; font: inherit; font-weight: 500;
           -webkit-app-region: no-drag; }
  button:active { opacity: .75; }
</style>
<h1>Couldn’t refresh Okou</h1>
<p>Check your connection and try again.</p>
<button autofocus>Try again</button>`);

const preferences = {
  partition: "persist:okou-chat",
  sandbox: true,
  contextIsolation: true,
  nodeIntegration: false,
  webSecurity: true,
  webviewTag: false,
  devTools: false,
};
// The 48 CSS px toolbar zooms with the page. The native controls stay
// 14 pt on macOS Tahoe and later, 12 pt on earlier releases.
const buttonSize = parseInt(process.getSystemVersion(), 10) >= 26 ? 14 : 12;
function windowButtonPosition(zoom) {
  return {
    x: Math.round(18 * Math.max(1, zoom)),
    y: Math.max(0, Math.round((48 * zoom - buttonSize) / 2)),
  };
}
const chatTitleBar = {
  titleBarStyle: "hidden",
  // Let Electron derive the safe area from the native button margins.
  titleBarOverlay: true,
  trafficLightPosition: windowButtonPosition(1),
};

function installWindowState(win, trusted, origin, connector, ready) {
  const contents = win.webContents;
  const visible = () => win.isVisible() && !win.isMinimized();
  let hiddenSince = null;
  let version;
  let request = 0;
  function sendVisibility() {
    if (ready() && internal(contents.getURL(), origin)) {
      contents.send("chat:visibility", visible());
    }
  }
  function visibilityChanged() {
    request++;
    hiddenSince = visible() ? null : (hiddenSince ?? Date.now());
    sendVisibility();
  }
  for (const event of ["hide", "show", "minimize", "restore"])
    win.on(event, visibilityChanged);
  contents.ipc.on("chat:idle", (event, id, safe) => {
    if (!ready() || !trusted(event) || id !== request) return;
    request++;
    if (
      !connector.active() &&
      canRefresh({ hiddenSince, now: Date.now(), visible: visible(), safe })
    ) {
      contents.reload();
    }
  });
  // Poll only an idle hidden window. A failed check leaves its Web app intact.
  const timer = setInterval(async () => {
    if (
      !version ||
      connector.active() ||
      !canRefresh({
        hiddenSince,
        now: Date.now(),
        visible: visible(),
        safe: true,
      })
    )
      return;
    const expected = request;
    try {
      const response = await contents.session.fetch(origin, {
        credentials: "omit",
        cache: "no-store",
        redirect: "error",
        signal: AbortSignal.timeout(10000),
      });
      if (!response.ok) return;
      const html = await response.text();
      if (
        expected === request &&
        ready() &&
        isNewVersion(html, version) &&
        BrowserWindow.getAllWindows().length === 1
      ) {
        contents.send("chat:check", ++request);
      }
    } catch {
      // Offline. Wait for the next idle check.
    }
  }, 300000).unref();
  contents.once("destroyed", () => clearInterval(timer));
  return (value) => {
    version = value;
    request++;
    // A freshly verified document needs a snapshot even without a window event.
    sendVisibility();
  };
}

// Multiple windows can share persist:okou-chat. Keep preview bypass headers
// isolated per webContents without overwriting another window's listener.
const previewHeaderEntries = new Map();
let previewHeaderSession = null;

function registerPreviewHeader(session, entry) {
  previewHeaderEntries.set(entry.contents.id, entry);
  if (previewHeaderSession !== session) {
    previewHeaderSession = session;
    session.webRequest.onBeforeSendHeaders((details, done) => {
      const headers = details.requestHeaders;
      const name = "x-vercel-protection-bypass";
      for (const key of Object.keys(headers)) {
        if (key.toLowerCase() === name) delete headers[key];
      }
      const target = previewHeaderEntries.get(details.webContentsId);
      if (
        target &&
        !target.contents.isDestroyed() &&
        details.frame === target.contents.mainFrame &&
        internal(target.contents.getURL(), target.origin) &&
        previewAPI(target.origin, details.url, target.usePreviewGateway)
      ) {
        headers[name] = target.previewCredential;
      }
      done({ requestHeaders: headers });
    });
  }
  return () => {
    previewHeaderEntries.delete(entry.contents.id);
    if (previewHeaderEntries.size === 0 && previewHeaderSession) {
      previewHeaderSession.webRequest.onBeforeSendHeaders(null);
      previewHeaderSession = null;
    }
  };
}

// This session outlives its windows. All privileged IPC belongs to a single
// WebContents, never a listener shared with the next account.
function openChat(config, reply, reportFailure, isForeignWindow) {
  if (
    !secure(config.destination) ||
    (config.transfer !== undefined && !secure(config.transfer)) ||
    !config.userId ||
    !config.orgId
  )
    throw new Error("Invalid chat destination");
  const origin = new URL(config.destination).origin;
  let signInOrigin = new URL(config.transfer ?? config.destination).origin;
  let exiting = false;
  const win = new BrowserWindow({
    width: 1280,
    height: 860,
    minWidth: 800,
    minHeight: 580,
    show: false,
    title: "Okou",
    ...chatTitleBar,
    webPreferences: {
      ...preferences,
      preload: path.join(__dirname, "preload.cjs"),
      additionalArguments: [
        "--okou-origin=" + origin,
        ...(config.usePreviewGateway === true
          ? ["--okou-preview-gateway"]
          : []),
      ],
    },
  });
  const contents = win.webContents;
  const ipcMain = contents.ipc;
  const session = contents.session;
  const trusted = (event) => !exiting && trustedFrame(event, contents, origin);
  configureNavigation(contents, origin, {
    allowed: (url) => canNavigate(url, origin, signInOrigin),
    preferences,
    shell,
  });
  let unregisterPreviewHeader;
  if (config.previewCredential) {
    unregisterPreviewHeader = registerPreviewHeader(session, {
      contents,
      origin,
      usePreviewGateway: config.usePreviewGateway,
      previewCredential: config.previewCredential,
    });
  }
  const connector = connectorHandoff(shell);
  function destroy() {
    if (exiting) return;
    exiting = true;
    connector.reset();
    unregisterPreviewHeader?.();
    session.setPermissionCheckHandler(null);
    session.setPermissionRequestHandler(null);
    // Destroy chat windows and their OAuth popups without closing floating approval popups.
    for (const window of BrowserWindow.getAllWindows()) {
      if (!isForeignWindow?.(window)) window.destroy();
    }
  }
  function finish(reason) {
    if (exiting) return;
    destroy();
    reply(reason);
  }
  function syncWindowButtons() {
    win.setWindowButtonPosition(windowButtonPosition(contents.zoomFactor));
  }
  let wantsWindow = false;
  let hideAfterFullScreen = false;
  let wantsSettings = false;
  let pendingThread;
  let deferredFailure;
  let retryNavigation;
  const canRetry = () => !!retryNavigation && contents.getURL() === retryPage;
  function retry() {
    const navigate = retryNavigation;
    retryNavigation = undefined;
    navigate?.();
  }
  ipcMain.on("chat:retry", (event) => {
    if (!exiting && canRetry() && event.senderFrame === contents.mainFrame)
      retry();
  });
  const page = watchChatPage(
    contents,
    origin,
    config,
    () => {
      connector.reset();
      setVersion(null);
    },
    (reason, cause, resume) => {
      const visible = win.isVisible() && !win.isMinimized();
      const phase = signInOrigin
        ? "initial"
        : visible
          ? "refresh"
          : "background";
      // Never send a URL, a provider message or a session identifier to Console.
      reportFailure(phase + " " + cause);
      if (visible && !signInOrigin && resume) {
        retryNavigation = resume;
        contents.loadURL(retryPage).then(show, () => {
          if (retryNavigation === resume) finish("failed");
        });
        return;
      }
      if (signInOrigin || wantsWindow || visible) return finish(reason);
      // A hidden reload must never steal focus. Retire the page now and
      // report the failure only on the next explicit open.
      deferredFailure = reason;
      destroy();
    },
  );
  const isReady = () => page.ready() && !exiting;
  const setVersion = installWindowState(
    win,
    trusted,
    origin,
    connector,
    isReady,
  );
  const show = () => {
    if (!wantsWindow) return;
    hideAfterFullScreen = false;
    if (deferredFailure) {
      const reason = deferredFailure;
      deferredFailure = undefined;
      return reply(reason);
    }
    if (exiting) return;
    if (!page.ready() && !canRetry()) return;
    if (win.isMinimized()) win.restore();
    win.show();
    win.focus();
    if (!page.ready()) return;
    wantsWindow = false;
    if (pendingThread && internal(contents.getURL(), origin)) {
      contents.send("chat:thread", pendingThread);
      pendingThread = undefined;
    }
    if (wantsSettings && internal(contents.getURL(), origin)) {
      wantsSettings = false;
      contents.send("chat:settings");
    }
  };
  const openSettings = () => {
    wantsWindow = true;
    wantsSettings = true;
    show();
  };
  installContextMenu(win, origin, isReady, require("electron"));
  installAppLinks(win, origin, isReady, { ipcMain, shell, dialog });

  win.on("close", (event) => {
    if (exiting) return;
    event.preventDefault();
    wantsWindow = false;
    wantsSettings = false;
    pendingThread = undefined;
    if (hideAfterFullScreen) return;
    if (!win.isFullScreen()) return win.hide();
    // Hiding a full-screen window directly leaves a black macOS Space.
    hideAfterFullScreen = true;
    win.setFullScreen(false);
  });
  win.on("leave-full-screen", () => {
    if (!hideAfterFullScreen || exiting || win.isDestroyed()) return;
    hideAfterFullScreen = false;
    win.hide();
  });
  let computer;
  const sendComputer = () => {
    if (isReady() && internal(contents.getURL(), origin)) {
      updateMenu(computer);
      if (computer) contents.send("chat:computer", computer);
    }
  };
  function receive({ show: request, connector: returned, update, thread }) {
    if (request || thread) {
      if (thread) pendingThread = thread.threadId;
      if (request?.settings) wantsSettings = true;
      wantsWindow = true;
      show();
    } else if (returned && isReady() && internal(contents.getURL(), origin)) {
      if (connector.receive(returned.result)) {
        wantsWindow = true;
        show();
      }
    } else if (update) {
      computer = update.computer;
      sendComputer();
    }
  }
  const updateMenu = installApplicationMenu(win, origin, {
    ready: isReady,
    settings: settingsMenuItem(openSettings),
    onZoom: syncWindowButtons,
    canRetry,
    retry,
    updates: () => reply('{"action":"updates"}'),
    quit: () => app.quit(),
  });
  ipcMain.handle("chat:verify", (event, userId, orgId, version) => {
    if (exiting || !page.verify(event, userId, orgId)) return false;
    // Each retry page follows a failed document. Walk backwards from the
    // verified page because Chromium evicts old entries when history fills.
    const history = contents.navigationHistory;
    let index = history.getActiveIndex() - 1;
    while (index >= 0 && history.getEntryAtIndex(index).url === retryPage) {
      history.removeEntryAtIndex(index--);
      if (index >= 0) history.removeEntryAtIndex(index--);
    }
    sendComputer();
    setVersion(version);
    if (signInOrigin) {
      // Chromium restores the origin's zoom before the first verified page.
      if (contents.zoomFactor !== 1) syncWindowButtons();
      signInOrigin = null;
      contents.navigationHistory.clear();
      reply("ready");
    }
    show();
    return true;
  });
  ipcMain.handle("chat:connector", (event, attemptId, url) => {
    if (!isReady() || !trusted(event)) return "failed";
    return connector.open(attemptId, url);
  });
  ipcMain.on("chat:cancel-connector", (event, attemptId) => {
    if (trusted(event)) connector.cancel(attemptId);
  });
  ipcMain.on("chat:failed", (event, reason) => {
    if (!exiting) page.failed(event, reason);
  });
  ipcMain.on("chat:account", (event, action, organizationId) => {
    if (!isReady() || !trusted(event)) return;
    const request = accountRequest(action, config.orgId, organizationId);
    if (request) reply(JSON.stringify(request));
  });
  ipcMain.on("chat:open", (event, action, deviceId, sessionId) => {
    if (!isReady() || !trusted(event)) return;
    const request = computerRequest(action, deviceId, sessionId);
    if (request) reply(JSON.stringify(request));
  });
  ipcMain.on("chat:setting", (event, payload) => {
    if (!isReady() || !trusted(event)) return;
    const request = settingRequest(payload);
    if (request) reply(JSON.stringify(request));
  });
  async function navigate() {
    const transfer = config.transfer;
    delete config.transfer;
    // Only a new Clerk transfer invalidates cookies. IndexedDB survives.
    if (transfer) await session.clearStorageData({ storages: ["cookies"] });
    if (!exiting) await win.loadURL(transfer ?? config.destination);
  }
  navigate().catch((error) => {
    if (signInOrigin && error.code !== "ERR_ABORTED") finish("failed");
  });
  return { receive, destroy, isHiding: () => hideAfterFullScreen };
}

function openApprovalPopup(config, reply) {
  if (
    !secure(config.destination) ||
    (config.transfer !== undefined && !secure(config.transfer)) ||
    !config.userId ||
    !config.orgId ||
    !validId(config.actionId)
  )
    throw new Error("Invalid approval destination");
  const origin = new URL(config.destination).origin;
  if (!isApprovalActionURL(config.destination, origin))
    throw new Error("Invalid approval action URL");
  let signInOrigin = new URL(config.transfer ?? config.destination).origin;
  let exiting = false;
  let readyReplied = false;
  const children = new Set();
  const bounds = approvalPopupBounds(screen.getPrimaryDisplay().workArea);
  const win = new BrowserWindow({
    ...bounds,
    show: false,
    frame: false,
    resizable: false,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    skipTaskbar: true,
    alwaysOnTop: true,
    hasShadow: true,
    roundedCorners: true,
    title: "Okou Approval",
    webPreferences: {
      ...preferences,
      preload: path.join(__dirname, "approval-preload.cjs"),
      additionalArguments: [
        "--okou-origin=" + origin,
        ...(config.usePreviewGateway === true
          ? ["--okou-preview-gateway"]
          : []),
      ],
    },
  });
  win.setAlwaysOnTop(true, "floating");
  win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  const contents = win.webContents;
  const ipcMain = contents.ipc;
  const session = contents.session;
  const trusted = (event) => !exiting && trustedFrame(event, contents, origin);
  configureApprovalNavigation(contents, origin, {
    allowed: (url) => canNavigate(url, origin, signInOrigin),
    preferences,
    shell,
    onChildWindow: (popup) => {
      children.add(popup);
      popup.once("closed", () => children.delete(popup));
    },
  });
  let unregisterPreviewHeader;
  if (config.previewCredential) {
    unregisterPreviewHeader = registerPreviewHeader(session, {
      contents,
      origin,
      usePreviewGateway: config.usePreviewGateway,
      previewCredential: config.previewCredential,
    });
  }
  function destroy() {
    if (exiting) return;
    exiting = true;
    unregisterPreviewHeader?.();
    for (const child of children) {
      if (!child.isDestroyed()) child.destroy();
    }
    children.clear();
    if (!win.isDestroyed()) win.destroy();
  }
  function finish(reason) {
    if (exiting) return;
    destroy();
    reply(reason);
  }
  const page = watchChatPage(
    contents,
    origin,
    config,
    () => {},
    (reason) => finish(reason),
  );
  const isReady = () => page.ready() && !exiting;
  win.on("close", (event) => {
    if (exiting) return;
    event.preventDefault();
    finish("dismiss");
  });
  ipcMain.handle("approval:verify", (event, userId, orgId) => {
    if (exiting || !page.verify(event, userId, orgId)) return false;
    if (signInOrigin) {
      signInOrigin = null;
      contents.navigationHistory.clear();
    }
    if (!readyReplied) {
      readyReplied = true;
      reply("ready");
    }
    win.showInactive();
    return true;
  });
  ipcMain.on("approval:failed", (event, reason) => {
    if (!exiting) page.failed(event, reason);
  });
  ipcMain.on("approval:dismiss", (event) => {
    if (isReady() && trusted(event)) finish("dismiss");
  });
  ipcMain.on("approval:settled", (event, actionId) => {
    if (!isReady() || !trusted(event)) return;
    const request = approvalRequest("settled", actionId);
    if (request) reply(JSON.stringify(request));
  });
  ipcMain.on("approval:open-thread", (event, threadId) => {
    if (!isReady() || !trusted(event)) return;
    const request = approvalRequest("openThread", threadId);
    if (request) reply(JSON.stringify(request));
  });
  async function navigate() {
    const transfer = config.transfer;
    delete config.transfer;
    if (transfer) await session.clearStorageData({ storages: ["cookies"] });
    if (!exiting) await win.loadURL(transfer ?? config.destination);
  }
  navigate().catch((error) => {
    if (signInOrigin && error.code !== "ERR_ABORTED") finish("failed");
  });
  return {
    destroy,
    owns: (candidate) => candidate === win || children.has(candidate),
  };
}

async function smokeTest() {
  const win = new BrowserWindow({
    show: false,
    ...chatTitleBar,
    webPreferences: {
      ...preferences,
      preload: path.join(__dirname, "preload.cjs"),
    },
  });
  try {
    await win.loadURL("about:blank");
    const isolated = await win.webContents.executeJavaScript(
      'typeof window.okouDesktop === "undefined" && typeof require === "undefined" && typeof process === "undefined"',
    );
    if (!isolated || !win.webContents.getLastWebPreferences().sandbox)
      throw new Error("Chat renderer isolation failed");
    if (win.getContentSize()[1] !== win.getSize()[1])
      throw new Error("Chat title bar does not fill its window");
  } finally {
    win.destroy();
  }
}

async function startDesktop(connect) {
  app.enableSandbox();
  const smoke = process.argv.includes("--smoke-test");
  const diagnostic = smoke || process.argv.includes("--auth-smoke-test");
  if (!diagnostic) {
    // Keep installed users' Chromium data. The preview has its own profile.
    const preview = app.name === "Okou Dev";
    const folder = preview ? "Okou Dev Chat" : "Okou Chat";
    let directory = path.join(app.getPath("appData"), folder);
    const profile = process.env.OKOU_DESKTOP_PREVIEW_PROFILE;
    if (preview && profile !== undefined) {
      if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(profile))
        throw new Error("Invalid desktop preview profile");
      directory = path.join(directory, "Previews", profile.toLowerCase());
    }
    app.setPath("userData", directory);
    if (!app.requestSingleInstanceLock()) {
      app.quit();
      return;
    }
  }

  let chat;
  let approval;
  let started = false;
  let quitting = false;
  let drained = false;
  const dispatch = connect((message) => {
    const event = JSON.parse(message);
    if (event.drained && quitting && !drained) {
      drained = true;
      app.quit();
      return;
    }
    if (quitting) return;
    if (event.quit) return app.quit();
    if (event.openApproval) {
      approval?.destroy();
      const { id, config } = event.openApproval;
      const reply = (payload) => {
        if (!quitting) dispatch("approval", JSON.stringify({ id, event: payload }));
      };
      try {
        approval = { id, ...openApprovalPopup(config, reply) };
      } catch {
        reply("failed");
      }
      return;
    }
    if (event.closeApproval) {
      if (approval && approval.id === event.closeApproval.id) {
        approval.destroy();
        approval = undefined;
      }
      return;
    }
    if (event.open) {
      chat?.destroy();
      const { id, config } = event.open;
      const reply = (event) => {
        if (!quitting) dispatch("chat", JSON.stringify({ id, event }));
      };
      try {
        const reportFailure = (detail) =>
          dispatch("chat-navigation-failed", detail);
        chat = {
          id,
          ...openChat(config, reply, reportFailure, (w) => approval?.owns(w)),
        };
      } catch {
        reply("failed");
      }
      return;
    }
    const command =
      event.show ??
      event.update ??
      event.connector ??
      event.thread ??
      event.close;
    if (!chat || chat.id !== command?.id) return;
    if (event.close) {
      chat.destroy();
      chat = undefined;
    } else {
      chat.receive(event);
    }
  });

  function reopen() {
    if (started && !quitting && !diagnostic) dispatch("reopen", "");
  }
  app.on("second-instance", reopen);
  app.on("activate", (_, hasVisibleWindows) => {
    const hasVisibleMainWindow =
      hasVisibleWindows &&
      BrowserWindow.getAllWindows().some(
        (w) => !approval?.owns(w) && w.isVisible() && !w.isMinimized(),
      );
    if (
      !hasVisibleMainWindow ||
      // A Dock click can arrive while the closing chat is still visible.
      chat?.isHiding() ||
      BrowserWindow.getAllWindows().some(
        (w) => !approval?.owns(w) && w.isMinimized(),
      )
    )
      reopen();
  });
  app.on("open-url", (event, url) => {
    event.preventDefault();
    if (started && !quitting && Buffer.byteLength(url) < 8191)
      dispatch("url", url);
  });
  // Closing a window keeps the host and tray running. Only a whole-app
  // quit drains the host, and repeated requests share the same completion.
  app.on("window-all-closed", () => {});
  app.on("before-quit", (event) => {
    if (!started || drained) return;
    event.preventDefault();
    if (quitting) return;
    quitting = true;
    approval?.destroy();
    approval = undefined;
    chat?.destroy();
    chat = undefined;
    dispatch("shutdown", "");
  });
  app.on("will-quit", () => dispatch("will-quit", ""));
  await app.whenReady();
  if (smoke) await smokeTest();
  started = true;
  dispatch("start", "");
}

module.exports = { startDesktop };
