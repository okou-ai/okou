"use strict";
const {
  app,
  BrowserWindow,
  dialog,
  ipcMain,
  Menu,
  shell,
} = require("electron");
const { installContextMenu } = require("./context-menu.cjs");
const path = require("node:path");
const readline = require("node:readline");
const {
  computerRequest,
  canOpenExternal,
  secure,
  internal,
  trustedFrame,
  permissionRequestHandler,
  acceptsIdentity,
  previewAPI,
  canNavigate,
  commandWAction,
  canRefresh,
  isNewVersion,
} = require("./policy.cjs");

app.enableSandbox();
app.setName("Okou Chat");
app.setPath("userData", path.join(app.getPath("appData"), "Okou Chat"));

const preferences = {
  partition: "okou-chat",
  sandbox: true,
  contextIsolation: true,
  nodeIntegration: false,
  webSecurity: true,
  webviewTag: false,
  devTools: false,
};
// Keep the workspace switcher at 46 pt. By default Electron mirrors the
// buttons' top inset below them, moving the switcher when the inset changes.
const chatTitleBar = {
  titleBarStyle: "hidden",
  titleBarOverlay: { height: 46 },
  trafficLightPosition: { x: 10, y: 19 },
};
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

function configureNavigation(contents, origin, allowed) {
  const openExternal = (url) => {
    if (canOpenExternal(url, origin)) shell.openExternal(url).catch(() => {});
  };
  contents.on("will-navigate", (event) => {
    if (allowed(event.url)) return;
    event.preventDefault();
    if (internal(contents.getURL(), origin)) openExternal(event.url);
  });
  contents.on("will-redirect", (event) => {
    if (event.isMainFrame && !allowed(event.url)) event.preventDefault();
  });
  contents.on("will-attach-webview", (event) => event.preventDefault());
  contents.setWindowOpenHandler(({ url }) => {
    if (!internal(contents.getURL(), origin)) return { action: "deny" };
    // The Web connector flows open a synchronous placeholder before obtaining
    // the provider URL. Preserve their WindowProxy, close and postMessage APIs.
    if (url === "about:blank") {
      return {
        action: "allow",
        overrideBrowserWindowOptions: {
          width: 640,
          height: 760,
          webPreferences: {
            ...preferences,
            preload: undefined,
            additionalArguments: [],
          },
        },
      };
    }
    if (internal(url, origin)) {
      contents.loadURL(url).catch(fail);
    } else {
      openExternal(url);
    }
    return { action: "deny" };
  });
  contents.on("did-create-window", (popup) => {
    const child = popup.webContents;
    const restrict = (event) => {
      if (
        event.isMainFrame &&
        event.url !== "about:blank" &&
        !secure(event.url)
      ) {
        event.preventDefault();
      }
    };
    child.on("will-navigate", restrict);
    child.on("will-redirect", restrict);
    child.setWindowOpenHandler(() => ({ action: "deny" }));
    child.on("will-attach-webview", (event) => event.preventDefault());
  });
  contents.session.setPermissionCheckHandler(
    (wc, permission, url) =>
      wc === contents &&
      internal(url, origin) &&
      ["media", "notifications"].includes(permission),
  );
  contents.session.setPermissionRequestHandler(
    permissionRequestHandler(contents, origin),
  );
}

// Poll only an idle hidden window. A failed check leaves its Web app intact.
function installRefresh(win, trusted, origin) {
  const contents = win.webContents;
  const visible = () => win.isVisible() && !win.isMinimized();
  let hiddenSince = null;
  let version;
  let request = 0;
  let manual = false;
  function check(explicit) {
    if (BrowserWindow.getAllWindows().length > 1) return;
    manual = explicit;
    contents.send("chat:check", ++request, explicit);
  }
  function visibilityChanged() {
    request++;
    hiddenSince = visible() ? null : (hiddenSince ?? Date.now());
  }
  for (const event of ["hide", "show", "minimize", "restore"])
    win.on(event, visibilityChanged);
  ipcMain.on("chat:idle", (event, id, safe) => {
    if (exiting || !trusted(event) || id !== request) return;
    request++;
    if (
      safe === true &&
      (manual ||
        canRefresh({ hiddenSince, now: Date.now(), visible: visible(), safe }))
    ) {
      contents.reload();
    } else if (manual) {
      void dialog.showMessageBox(win, {
        message: "Finish your current action before refreshing Okou.",
      });
    }
  });
  setInterval(async () => {
    if (
      !version ||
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
      if (expected === request && !exiting && isNewVersion(html, version))
        check(false);
    } catch {
      // Offline. Wait for the next idle check.
    }
  }, 300000).unref();
  return {
    manual: () => check(true),
    setVersion(value) {
      version = value;
      request++;
    },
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
  configureNavigation(contents, origin, (url) =>
    canNavigate(url, origin, signInOrigin),
  );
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
  const refresh = installRefresh(win, trusted, origin);
  Menu.setApplicationMenu(
    Menu.buildFromTemplate([
      {
        label: "Okou",
        submenu: [
          {
            label: "Quit Chat",
            accelerator: "Command+Q",
            click: () => finish("closed"),
          },
        ],
      },
      { role: "editMenu" },
      {
        label: "View",
        submenu: [
          {
            label: "Refresh Okou",
            accelerator: "Command+R",
            click: refresh.manual,
          },
          { role: "resetZoom" },
          { role: "zoomIn" },
          { role: "zoomOut" },
          { role: "togglefullscreen" },
        ],
      },
      {
        role: "windowMenu",
        submenu: [{ role: "minimize" }, { role: "zoom" }, { role: "close" }],
      },
    ]),
  );

  let ready = false;
  installContextMenu(win, origin, () => ready && !exiting, require("electron"));
  let wantsWindow = false;
  contents.on("before-input-event", (event, input) => {
    if (!ready || exiting) return;
    const action = commandWAction(input, contents, origin);
    if (!action) return;
    event.preventDefault();
    if (action === "home") contents.send("chat:home");
    if (action === "close") win.close();
  });
  const show = () => {
    if (!ready || !wantsWindow || exiting) return;
    wantsWindow = false;
    if (win.isMinimized()) win.restore();
    win.show();
    win.focus();
  };
  win.on("close", (event) => {
    if (exiting) return;
    event.preventDefault();
    wantsWindow = false;
    win.hide();
  });
  let computer;
  const sendComputer = () => {
    if (ready && !exiting && computer && internal(contents.getURL(), origin)) {
      contents.send("chat:computer", computer);
    }
  };
  lines.on("line", (line) => {
    if (line === "show") {
      wantsWindow = true;
      show();
      return;
    }
    try {
      const update = JSON.parse(line);
      if (update.computer) {
        computer = update.computer;
        sendComputer();
      } else if (
        ready &&
        !exiting &&
        internal(contents.getURL(), origin) &&
        update.threadId
      ) {
        contents.send("chat:thread", update.threadId);
      }
    } catch {
      fail();
    }
  });
  contents.on("render-process-gone", fail);
  contents.on("did-fail-load", (_, code, _description, _url, mainFrame) => {
    if (mainFrame && code !== -3) fail();
  });
  contents.on("did-start-navigation", (event) => {
    if (event.isMainFrame && !event.isSameDocument) {
      ready = false;
      refresh.setVersion(null);
    }
  });
  ipcMain.handle("chat:verify", (event, userId, orgId, version) => {
    if (!trusted(event) || exiting) return false;
    if (!acceptsIdentity(config, userId, orgId)) {
      fail();
      return false;
    }
    ready = true;
    sendComputer();
    refresh.setVersion(version);
    if (signInOrigin) {
      signInOrigin = null;
      contents.navigationHistory.clear();
      process.stdout.write("ready\n");
    }
    show();
    return true;
  });
  ipcMain.on("chat:failed", (event) => {
    if (trusted(event)) fail();
  });
  ipcMain.on("chat:open", (event, action, connectionId, sessionId) => {
    if (exiting || !ready || !trusted(event)) return;
    const request = computerRequest(action, connectionId, sessionId);
    if (request) process.stdout.write(JSON.stringify(request) + "\n");
  });
  const transfer = config.transfer;
  delete config.transfer;
  await win.loadURL(transfer);
}

async function start() {
  await app.whenReady();
  app.dock?.hide();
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
  process.stdout.on("error", () => app.exit());
  lines.on("close", () => app.exit());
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
