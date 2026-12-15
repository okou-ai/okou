"use strict";
const {
  app,
  BrowserWindow,
  ipcMain,
  Menu,
  powerMonitor,
  shell,
} = require("electron");
const { createHash } = require("node:crypto");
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
  const smoke = process.argv.includes("--smoke-test");
  const { origin } = new URL(smoke ? "https://desktop.invalid" : config.origin);
  if (
    !smoke &&
    (!internal(config.origin, origin) ||
      !config.ticket ||
      !config.userId ||
      !config.orgId)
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
          {
            id: "refresh",
            label: "Refresh Okou",
            visible: false,
            click: () => requestCheck(true),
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
  if (smoke) {
    setTimeout(fail, 15000).unref();
    await win.loadURL("about:blank");
    const isolated = await contents.executeJavaScript(
      'typeof window.okouDesktop?.start === "function" && typeof require === "undefined" && typeof process === "undefined"',
    );
    if (!isolated || !contents.getLastWebPreferences().sandbox) return fail();
    process.stdout.write("smoke-ok\n", () => app.exit(0));
    return;
  }
  const preview = origin.match(/^https:\/\/(staging|pr-[0-9]+)-app\.omby\.ai$/);
  if (preview && config.previewAccess) {
    const api = "https://" + preview[1] + "-api.vm6.ai";
    contents.session.webRequest.onBeforeSendHeaders(
      { urls: [api + "/api/*"] },
      (details, callback) => {
        if (
          new URL(details.url).origin === api &&
          details.webContentsId === contents.id
        ) {
          details.requestHeaders["x-vercel-protection-bypass"] =
            config.previewAccess;
        }
        callback({ requestHeaders: details.requestHeaders });
      },
    );
  }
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
  contents.on("will-redirect", (event) => {
    if (event.isMainFrame && !internal(event.url, origin))
      event.preventDefault();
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
  let currentAsset;
  let updateSince = null;
  let requestId = 0;
  let manual = false;
  const refreshItem = Menu.getApplicationMenu().getMenuItemById("refresh");
  let wantsWindow = true;
  let reloading = false;
  let deadline;
  const visible = () => win.isVisible() && !win.isMinimized();
  function visibility() {
    requestId++;
    report("busy");
    if (visible()) {
      hiddenSince = null;
      report("visible");
    } else {
      hiddenSince ??= Date.now();
      report("hidden");
      setTimeout(() => {
        if (!visible()) requestCheck(false);
      }, 1000).unref();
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
  ipcMain.on("chat:ready", (event, script, sessionId) => {
    if (!trusted(event) || stopping) return;
    currentAsset = script;
    clearTimeout(deadline);
    reloading = false;
    if (!ready) {
      // Identify just this Web session for native crash cleanup. Never put
      // a session token or a raw Clerk identifier on the event pipe.
      if (
        typeof sessionId === "string" &&
        /^sess_[A-Za-z0-9]{1,128}$/.test(sessionId)
      ) {
        report(
          "session " + createHash("sha256").update(sessionId).digest("hex"),
        );
      }
      ready = true;
      report("ready");
      if (wantsWindow) show();
    }
  });
  function requestCheck(explicit) {
    if (stopping || !ready || reloading || (!explicit && visible())) return;
    manual = explicit;
    contents.send("chat:check", ++requestId);
  }
  ipcMain.on("chat:idle", (event, id, safe) => {
    if (id !== requestId || !trusted(event) || stopping || reloading) return;
    requestId++;
    if (
      updateSince !== null &&
      safe === true &&
      (manual ||
        canRefresh({
          hiddenSince,
          now: Date.now(),
          locked,
          visible: visible(),
          safe,
        }))
    ) {
      reloading = true;
      updateSince = null;
      refreshItem.visible = false;
      report("busy");
      deadline = setTimeout(fail, 45000);
      contents.reload();
      return;
    }
    report(safe === true && !visible() ? "safe" : "busy");
  });
  // Poll the entry HTML, never a running conversation. A failed or redirected
  // version check leaves this build untouched. Coalesce consecutive releases.
  let checking = false;
  let lastPoll = 0;
  async function checkForUpdate() {
    if (checking || stopping || !ready || reloading || !currentAsset) return;
    if (Date.now() - lastPoll < 300000) {
      requestCheck(false);
      return;
    }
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
      if (
        !next ||
        !internal(new URL(next, origin).href, origin) ||
        stopping ||
        reloading
      )
        return;
      lastPoll = Date.now();
      updateSince =
        currentAsset === new URL(next, origin).href
          ? null
          : (updateSince ?? lastPoll);
      refreshItem.visible =
        updateSince !== null && lastPoll - updateSince >= 86400000;
      requestCheck(false);
    } catch {
      // Keep the current chat available offline.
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
  // Only a validated conversation UUID can cross back into native preferences.
  const threadId = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
  contents.on("did-navigate-in-page", (_, url, mainFrame) => {
    if (!ready || !mainFrame || !internal(url, origin)) return;
    const pathname = new URL(url).pathname;
    if (pathname === "/") report("thread -");
    const id = pathname.match(/^\/chats\/([^/]+)$/)?.[1];
    if (id && threadId.test(id)) report("thread " + id);
  });
  await win.loadURL(
    threadId.test(config.thread) ? origin + "/chats/" + config.thread : origin,
  );
}
