"use strict";
const { app, BrowserWindow, ipcMain, shell } = require("electron");
const { installApplicationMenu } = require("./application-menu.cjs");
const { installContextMenu } = require("./context-menu.cjs");
const path = require("node:path");
const readline = require("node:readline");
const {
  accountRequest,
  computerRequest,
  settingRequest,
  connectorHandoff,
  settingsMenuItem,
  refreshMenuItem,
  configureNavigation,
  installAppLinks,
  secure,
  internal,
  trustedFrame,
  watchChatPage,
  previewAPI,
  canNavigate,
  canRefresh,
  isNewVersion,
} = require("./policy.cjs");

app.enableSandbox();
app.setPath("userData", path.join(app.getPath("appData"), "Okou Chat"));

const preferences = {
  partition: "persist:okou-chat",
  sandbox: true,
  contextIsolation: true,
  nodeIntegration: false,
  webSecurity: true,
  webviewTag: false,
  devTools: false,
};
// Keep the safe area stable when the workspace sheet takes over the title bar.
const chatTitleBar = {
  titleBarStyle: "hidden",
  titleBarOverlay: { height: 46 },
  trafficLightPosition: { x: 10, y: 19 },
};
// Center the 14 pt controls in the 48 pt toolbar. Older pages still
// request the inset sheet with its 8 pt margin, border and 56 pt header.
const workspaceButtons = { x: 18, y: 17 };
const insetWorkspaceButtons = { x: 29, y: 30 };
let exiting = false;

function finish(event) {
  if (exiting) return;
  exiting = true;
  for (const window of BrowserWindow.getAllWindows()) window.hide();
  process.stdout.write(event + "\n", () =>
    app.exit(event === "failed" ? 1 : 0),
  );
}

function fail() {
  finish("failed");
}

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
  ipcMain.on("chat:idle", (event, id, safe) => {
    if (exiting || !trusted(event) || id !== request) return;
    request++;
    if (
      !connector.active() &&
      canRefresh({ hiddenSince, now: Date.now(), visible: visible(), safe })
    ) {
      contents.reload();
    }
  });
  // Poll only an idle hidden window. A failed check leaves its Web app intact.
  setInterval(async () => {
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
        !exiting &&
        isNewVersion(html, version) &&
        BrowserWindow.getAllWindows().length === 1
      ) {
        contents.send("chat:check", ++request);
      }
    } catch {
      // Offline. Wait for the next idle check.
    }
  }, 300000).unref();
  return (value) => {
    version = value;
    request++;
    // A freshly verified document needs a snapshot even without a window event.
    sendVisibility();
  };
}

async function openChat(config, lines) {
  if (
    !secure(config.destination) ||
    !secure(config.transfer) ||
    !config.userId ||
    !config.orgId
  )
    return fail();
  const origin = new URL(config.destination).origin;
  let signInOrigin = new URL(config.transfer).origin;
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
  const trusted = (event) => trustedFrame(event, contents, origin);
  configureNavigation(contents, origin, {
    allowed: (url) => canNavigate(url, origin, signInOrigin),
    preferences,
    shell,
  });
  if (config.previewCredential) {
    // Keep the preview value in the main process. Re-evaluate redirects and
    // never forward the header on behalf of another frame, origin or popup.
    contents.session.webRequest.onBeforeSendHeaders((details, done) => {
      const headers = details.requestHeaders;
      const name = "x-vercel-protection-bypass";
      for (const key of Object.keys(headers)) {
        if (key.toLowerCase() === name) delete headers[key];
      }
      if (
        details.webContentsId === contents.id &&
        details.frame === contents.mainFrame &&
        internal(contents.getURL(), origin) &&
        previewAPI(origin, details.url, config.usePreviewGateway)
      ) {
        headers[name] = config.previewCredential;
      }
      done({ requestHeaders: headers });
    });
  }
  const connector = connectorHandoff(shell);
  let workspaceTitlebar = false;
  function setWorkspaceTitlebar(mode) {
    if (mode === workspaceTitlebar || win.isDestroyed()) return;
    workspaceTitlebar = mode;
    const buttons = mode === "flush" ? workspaceButtons : insetWorkspaceButtons;
    win.setWindowButtonPosition(
      mode ? buttons : chatTitleBar.trafficLightPosition,
    );
  }
  let wantsWindow = false;
  let wantsSettings = false;
  let pendingThread;
  let deferredFailure;
  const page = watchChatPage(
    contents,
    origin,
    config,
    () => {
      connector.reset();
      setWorkspaceTitlebar(false);
      setVersion(null);
    },
    (reason) => {
      if (
        signInOrigin ||
        wantsWindow ||
        (win.isVisible() && !win.isMinimized())
      )
        return finish(reason);
      // Keep the Dock and control pipe alive without retaining the failed
      // page. The next explicit open hands recovery to the native host.
      deferredFailure = reason;
      app.once("window-all-closed", (event) => event.preventDefault());
      for (const window of BrowserWindow.getAllWindows()) window.destroy();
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
    if (!wantsWindow || exiting) return;
    if (deferredFailure) return finish(deferredFailure);
    if (!page.ready()) return;
    wantsWindow = false;
    if (win.isMinimized()) win.restore();
    win.show();
    win.focus();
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
  installAppLinks(win, origin, isReady, require("electron"));

  // The host starts us as an agent and grants the Dock and menu together.
  // Reopening from the Dock must reuse the verified, possibly hidden window.
  app.on("activate", (_, hasVisibleWindows) => {
    if (signInOrigin || exiting) return;
    if (!deferredFailure && hasVisibleWindows && !win.isMinimized()) return;
    wantsWindow = true;
    show();
  });
  app.on("browser-window-focus", () => {
    if (!exiting) process.stdout.write("focus\n");
  });
  win.on("close", (event) => {
    if (exiting) return;
    event.preventDefault();
    wantsWindow = false;
    wantsSettings = false;
    pendingThread = undefined;
    win.hide();
  });
  let computer;
  const sendComputer = () => {
    if (isReady() && computer && internal(contents.getURL(), origin)) {
      updateMenu(computer);
      contents.send("chat:computer", computer);
    }
  };
  lines.on("line", (line) => {
    if (line === "chat-menu") {
      app.setActivationPolicy("regular");
      return;
    }
    if (line === "native-menu") {
      app.setActivationPolicy("accessory");
      process.stdout.write("native-menu\n");
      return;
    }
    if (line === "settings") {
      openSettings();
      return;
    }
    if (line === "show") {
      wantsWindow = true;
      show();
      return;
    }
    try {
      const update = JSON.parse(line);
      if (update.connectorReturn) {
        if (
          isReady() &&
          internal(contents.getURL(), origin) &&
          connector.receive(update.connectorReturn)
        ) {
          wantsWindow = true;
          show();
        }
      } else if (update.computer) {
        computer = update.computer;
        sendComputer();
      } else if (update.threadId) {
        // The host follows the target with a show command.
        pendingThread = update.threadId;
      }
    } catch {
      fail();
    }
  });
  const updateMenu = installApplicationMenu(win, origin, {
    ready: isReady,
    settings: settingsMenuItem(openSettings),
    refresh: refreshMenuItem(contents, origin, BrowserWindow),
    updates: () => process.stdout.write('{"action":"updates"}\n'),
    quit: () => app.quit(),
  });
  ipcMain.handle("chat:verify", (event, userId, orgId, version) => {
    if (exiting || !page.verify(event, userId, orgId)) return false;
    sendComputer();
    setVersion(version);
    if (signInOrigin) {
      signInOrigin = null;
      contents.navigationHistory.clear();
      process.stdout.write("ready\n");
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
  ipcMain.on("chat:failed", (event) => {
    if (!exiting) page.authFailed(event);
  });
  ipcMain.on("chat:workspace-titlebar", (event, mode) => {
    if (
      isReady() &&
      trusted(event) &&
      (typeof mode === "boolean" || mode === "flush")
    )
      setWorkspaceTitlebar(mode);
  });
  ipcMain.on("chat:account", (event, action, organizationId) => {
    if (!isReady() || !trusted(event)) return;
    const request = accountRequest(action, config.orgId, organizationId);
    if (request) process.stdout.write(JSON.stringify(request) + "\n");
  });
  ipcMain.on("chat:open", (event, action, connectionId, sessionId) => {
    if (!isReady() || !trusted(event)) return;
    const request = computerRequest(action, connectionId, sessionId);
    if (request) process.stdout.write(JSON.stringify(request) + "\n");
  });
  ipcMain.on("chat:setting", (event, payload) => {
    if (!isReady() || !trusted(event)) return;
    const request = settingRequest(payload);
    if (request) process.stdout.write(JSON.stringify(request) + "\n");
  });
  const transfer = config.transfer;
  delete config.transfer;
  // Another user's Clerk cookies can block the native sign-in transfer.
  await contents.session.clearStorageData({ storages: ["cookies"] });
  try {
    await win.loadURL(transfer);
  } catch (error) {
    // The first document can verify and be replaced before its last asset
    // loads. Only the current navigation owns recovery after the handoff.
    if (signInOrigin && error.code !== "ERR_ABORTED") fail();
  }
}

async function start() {
  await app.whenReady();
  app.setActivationPolicy("accessory");
  if (process.argv.includes("--smoke-test")) {
    setTimeout(fail, 15000).unref();
    const win = new BrowserWindow({
      show: false,
      ...chatTitleBar,
      webPreferences: {
        ...preferences,
        preload: path.join(__dirname, "preload.cjs"),
      },
    });
    await win.loadURL("about:blank");
    const isolated = await win.webContents.executeJavaScript(
      'typeof window.okouDesktop === "undefined" && typeof require === "undefined" && typeof process === "undefined"',
    );
    if (!isolated || !win.webContents.getLastWebPreferences().sandbox)
      return fail();
    // The web surface must reach the top of the window, including on launch
    // before the first chat is shown.
    if (win.getContentSize()[1] !== win.getSize()[1]) return fail();
    return finish("smoke-ok");
  }
  const lines = readline.createInterface({ input: process.stdin });
  // The Dock and the application menu both ask the host to drain and quit.
  // Pipe closure and helper failures use app.exit() and never request a quit.
  app.on("before-quit", (event) => {
    event.preventDefault();
    finish("quit-okou");
  });
  const hostDisconnected = () => {
    // Exiting can reject a still-pending loadURL after the page verified.
    exiting = true;
    app.exit();
  };
  process.stdout.on("error", hostDisconnected);
  lines.on("close", hostDisconnected);
  lines.once("line", (line) => {
    try {
      openChat(JSON.parse(line), lines).catch(fail);
    } catch {
      fail();
    }
  });
  process.stdout.write("prepare\n");
}
start().catch(fail);
