"use strict";
const {
  app,
  BrowserWindow,
  ipcMain,
  Menu,
  powerMonitor,
  shell,
} = require("electron");
const path = require("node:path");
const readline = require("node:readline");
const { internal, trustedFrame, canRefresh } = require("./policy.cjs");

app.enableSandbox();
app.setName("Okou Chat");
app.setPath("userData", path.join(app.getPath("appData"), "Okou Chat"));
const lines = readline.createInterface({ input: process.stdin });
let started = false;
let stopping = false;
let win;
let ready = false;
function report(event) {
  if (!stopping) process.stdout.write(event + "\n");
}
function fail() {
  report("failed");
  app.exit(1);
}
function show() {
  if (!ready || stopping) return;
  if (win.isMinimized()) win.restore();
  win.show();
  win.focus();
}
function stop() {
  if (stopping) return;
  stopping = true;
  if (!win || win.isDestroyed()) return app.exit();
  win.hide();
  win.webContents.send("chat:stop");
  setTimeout(() => app.exit(), 2000).unref();
}
process.stdout.on("error", stop);
lines.on("close", stop);
lines.on("line", (line) => {
  if (started) {
    if (line === "show") show();
    return;
  }
  started = true;
  boot(line).catch(fail);
});

async function boot(line) {
  const config = JSON.parse(line);
  const { origin } = new URL(config.origin);
  if (
    !internal(config.origin, origin) ||
    !config.ticket ||
    !config.userId ||
    !config.orgId
  ) {
    throw new Error("Invalid Desktop session");
  }
  await app.whenReady();
  if (stopping) return;
  app.dock?.hide();
  Menu.setApplicationMenu(
    Menu.buildFromTemplate([
      {
        label: "Okou",
        submenu: [
          { label: "This Mac", click: () => report("controls") },
          {
            label: "Quit Okou",
            accelerator: "Command+Q",
            click: () => report("quit"),
          },
        ],
      },
      { role: "editMenu" },
      {
        role: "viewMenu",
        submenu: [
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
  win = new BrowserWindow({
    width: 1280,
    height: 860,
    minWidth: 800,
    minHeight: 580,
    show: false,
    title: "Okou",
    backgroundColor: "#faf5f3",
    webPreferences: {
      preload: path.join(__dirname, "preload.cjs"),
      partition: "chat",
      sandbox: true,
      contextIsolation: true,
      nodeIntegration: false,
      webSecurity: true,
      webviewTag: false,
      devTools: false,
    },
  });
  const contents = win.webContents;
  const trusted = (event) => trustedFrame(event, contents, origin);
  const openExternal = (url) => {
    if (
      URL.canParse(url) &&
      ["https:", "http:"].includes(new URL(url).protocol)
    ) {
      shell.openExternal(url).catch(() => {});
    }
  };
  contents.setWindowOpenHandler(({ url }) => {
    openExternal(url);
    return { action: "deny" };
  });
  contents.on("will-navigate", (event, url) => {
    if (!internal(url, origin)) {
      event.preventDefault();
      openExternal(url);
    }
  });
  contents.on("will-redirect", (event, url, _, mainFrame) => {
    if (mainFrame && !internal(url, origin)) event.preventDefault();
  });
  contents.on("will-attach-webview", (event) => event.preventDefault());
  contents.on("render-process-gone", fail);
  contents.on("did-fail-load", (_, code, _description, _url, mainFrame) => {
    if (mainFrame && code !== -3) fail();
  });
  contents.session.setPermissionCheckHandler(
    (wc, permission, url) =>
      wc === contents && internal(url, origin) && permission === "media",
  );
  contents.session.setPermissionRequestHandler(
    (wc, permission, callback, detail) => {
      callback(
        wc === contents &&
          detail.isMainFrame &&
          internal(detail.requestingUrl, origin) &&
          permission === "media" &&
          detail.mediaTypes?.length === 1 &&
          detail.mediaTypes[0] === "audio",
      );
    },
  );

  ipcMain.handle("chat:start", (event) => {
    if (stopping || !trusted(event)) throw new Error("Invalid chat frame");
    const ticket = config.ticket;
    config.ticket = null;
    return { ticket, userId: config.userId, orgId: config.orgId };
  });
  ipcMain.on("chat:stopped", (event) => {
    if (stopping && trusted(event)) app.exit();
  });
  for (const action of ["controls", "signOut", "workspace", "failed"]) {
    ipcMain.on("chat:" + action, (event) => {
      if (trusted(event) && (ready || action === "failed")) report(action);
    });
  }
  let hiddenSince = null;
  let locked = false;
  let safe = false;
  let wantsWindow = true;
  let reloading = false;
  let deadline;
  const visible = () => win.isVisible() && !win.isMinimized();
  function visibility() {
    if (visible()) {
      hiddenSince = null;
      report("visible");
    } else {
      hiddenSince ??= Date.now();
      report("hidden");
    }
  }
  for (const event of ["hide", "show", "minimize", "restore"])
    win.on(event, visibility);
  win.on("close", (event) => {
    if (!stopping) {
      event.preventDefault();
      wantsWindow = false;
      win.hide();
    }
  });
  app.on("activate", show);
  ipcMain.on("chat:ready", (event) => {
    if (!trusted(event) || stopping) return;
    clearTimeout(deadline);
    reloading = false;
    if (!ready) {
      ready = true;
      report("ready");
      if (wantsWindow) show();
    }
  });
  ipcMain.on("chat:idle", (event, value) => {
    if (!trusted(event)) return;
    safe = value === true;
    report(safe ? "safe" : "busy");
  });
  // Check the deployed script, since the displayed version may outlive a build.
  let checking = false;
  const eligible = () =>
    !stopping &&
    ready &&
    !reloading &&
    canRefresh({
      hiddenSince,
      now: Date.now(),
      locked,
      visible: visible(),
      safe,
    });
  async function checkForUpdate() {
    if (checking || !eligible()) return;
    checking = true;
    try {
      const response = await contents.session.fetch(origin, {
        cache: "no-store",
        credentials: "omit",
        redirect: "error",
        signal: AbortSignal.timeout(10000),
      });
      if (!response.ok) return;
      const html = await response.text();
      const next = html.match(/src=["']([^"']*\/index-[\w-]+\.js)["']/)?.[1];
      if (!next || !eligible()) return;
      const current = await contents.executeJavaScript(
        "Array.from(document.scripts).map(s => s.src).find(src => /\\/index-[\\w-]+\\.js$/.test(src))",
      );
      if (!current || current === new URL(next, origin).href || !eligible())
        return;
      reloading = true;
      safe = false;
      report("busy");
      deadline = setTimeout(fail, 45000);
      contents.reload();
    } catch {
      // A failed version check leaves the current chat available.
    } finally {
      checking = false;
    }
  }
  setInterval(checkForUpdate, 60000).unref();
  powerMonitor.on("lock-screen", () => {
    locked = true;
    void checkForUpdate();
  });
  powerMonitor.on("unlock-screen", () => {
    locked = false;
  });
  await win.loadURL(origin);
}
