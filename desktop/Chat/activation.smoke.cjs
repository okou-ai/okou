"use strict";

// PR-only fixture. The production entry point uses a Node-API binding.
// Replace only that boundary and HTTP to exercise real Chromium windows.
const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const { mkdtempSync, rmSync } = require("node:fs");
const path = require("node:path");
const { app, BrowserWindow, Menu } = require("electron");
const origin = "https://chat.example.test/";

async function checkActivation(bundle, waitingFor) {
  const profile = mkdtempSync(path.join(app.getPath("temp"), "okou-chat-"));
  const check = async (scenario, expected) => {
    waitingFor("activation " + scenario);
    const child = spawn(
      process.execPath,
      [__filename, profile, scenario, bundle],
      {
        stdio: ["ignore", "pipe", "inherit"],
      },
    );
    const finished = once(child, "close");
    let output = "";
    for await (const chunk of child.stdout) output += chunk;
    assert.equal((await finished)[0], 0, scenario + " " + output);
    const events = output.trim().split("\n");
    assert.deepEqual(
      events,
      ["start", ...expected, "shutdown", "will-quit"],
      scenario,
    );
    console.log("Chat", scenario, events);
  };
  try {
    const reopen = ["ready", "reopened"];
    await check("activation", reopen);
    await check("restart", reopen);
    await check("switch", reopen);
    await check("fullscreen", reopen);
    await check("dock-quit", ["ready"]);
    await check("host-stop", ["ready"]);
    await check("auth", ["ready", "auth-failed"]);
    await check("renderer", ["ready", "failed"]);
    await check("refresh", [
      "ready",
      "refresh http=503",
      "offline",
      "refresh net=-2",
      "retried",
    ]);
    await check("script", ["failed"]);
    await check("entry", ["failed"]);
    await check("reload", [
      "ready",
      "cancelled",
      "resumed",
      "open-thread",
      "hidden",
      "failed",
    ]);
    await check("replace", ["ready", "ready", "reopened"]);
    await check("native", []);
  } finally {
    rmSync(profile, { recursive: true, force: true });
  }
}

async function closeFullScreen(win, reopen) {
  const entered = once(win, "enter-full-screen");
  win.setFullScreen(true);
  await entered;

  const closing = once(win, "close");
  const left = once(win, "leave-full-screen");
  win.close();
  await closing;
  // macOS still reports a visible window during the exit animation.
  if (reopen) app.emit("activate", {}, true);
  await left;
  assert.equal(win.isFullScreen(), false);
}

async function checkRefresh(win, setResponse) {
  const contents = win.webContents;
  const item = (id) => Menu.getApplicationMenu().getMenuItemById(id);
  const thread = origin + "chats/current?panel=files";
  await contents.executeJavaScript(
    'history.pushState({}, "", "/chats/current?panel=files")',
  );
  assert.equal(contents.getURL(), thread);
  assert.equal(
    await contents.executeJavaScript('fetch("/api/test").then(r => r.status)'),
    404,
  );

  async function offline(trigger) {
    const loaded = new Promise((resolve) => {
      contents.on("did-finish-load", function finished() {
        if (!contents.getURL().startsWith("data:")) return;
        contents.off("did-finish-load", finished);
        resolve();
      });
    });
    trigger();
    await loaded;
    assert.deepEqual(BrowserWindow.getAllWindows(), [win]);
    assert.ok(win.isVisible());
    assert.ok(item("refresh").enabled);
    assert.ok(!item("settings").enabled);
    assert.equal(
      await contents.executeJavaScript("typeof window.okouDesktop"),
      "undefined",
    );
    assert.equal(
      await contents.executeJavaScript(
        'document.querySelector("button").innerText',
      ),
      "Try again",
    );
  }

  setResponse(503);
  assert.equal(item("refresh").accelerator, "Command+R");
  assert.ok(item("refresh").enabled);
  await offline(() => item("refresh").click());
  process.stdout.write("offline\n");

  // Keep the first retry offline, then recover via the shortcut.
  setResponse("network");
  const point = await contents.executeJavaScript(`
    new Promise(resolve => requestAnimationFrame(() => {
      const rect = document.querySelector("button").getBoundingClientRect();
      resolve({x: Math.round(rect.x + rect.width/2), y: Math.round(rect.y + rect.height/2)});
    }))
  `);
  await offline(() => {
    for (const type of ["mouseDown", "mouseUp"])
      contents.sendInputEvent({
        ...point,
        type,
        button: "left",
        clickCount: 1,
      });
  });

  setResponse(200);
  const loaded = once(contents, "did-finish-load");
  item("refresh").click();
  await loaded;
  assert.equal(contents.getURL(), thread);
  const visible = () =>
    contents.executeJavaScript("document.body.checkVisibility()");
  assert.equal(await visible(), false);
  assert.ok(!item("settings").enabled);
  assert.ok(
    await contents.executeJavaScript('window.okouDesktop.verify("user","org")'),
  );
  assert.ok(await visible());
  assert.ok(item("settings").enabled);
  assert.deepEqual(
    contents.navigationHistory.getAllEntries().map((entry) => entry.url),
    [origin, thread],
  );
  assert.deepEqual(BrowserWindow.getAllWindows(), [win]);
  assert.ok(win.isVisible());
  process.stdout.write("retried\n");
  app.quit();
}

async function checkReload(win, setStatus, sendThread) {
  const contents = win.webContents;
  const reload = () => {
    const loaded = once(contents, "did-finish-load");
    contents.reload();
    return loaded;
  };
  const verify = () =>
    contents.executeJavaScript('window.okouDesktop.verify("user","org")');
  const item = (id) => Menu.getApplicationMenu().getMenuItemById(id);
  const original = win.getWindowButtonPosition();
  const radius = parseInt(process.getSystemVersion(), 10) >= 26 ? 7 : 6;
  assert.deepEqual(original, { x: 18, y: 24 - radius });

  // A non-default zoom makes even a transient reset to startup geometry visible.
  item("zoomIn").click({}, win, contents);
  const zoomed = win.getWindowButtonPosition();
  assert.ok(contents.zoomFactor > 1);
  assert.equal(zoomed.y + radius, Math.round(24 * contents.zoomFactor));
  setStatus(200);
  const started = once(contents, "did-start-navigation");
  const loaded = once(contents, "did-finish-load");
  item("refresh").click();
  await started;
  assert.deepEqual(win.getWindowButtonPosition(), zoomed);
  await loaded;
  assert.deepEqual(win.getWindowButtonPosition(), zoomed);
  assert.ok(await verify());
  assert.deepEqual(win.getWindowButtonPosition(), zoomed);
  item("zoomOut").click({}, win, contents);
  assert.deepEqual(win.getWindowButtonPosition(), original);

  win.close();
  await reload();
  assert.deepEqual(win.getWindowButtonPosition(), original);
  app.emit("activate", {}, false);
  assert.equal(win.isVisible(), false);
  win.close();
  assert.ok(await verify());
  assert.equal(win.isVisible(), false);
  process.stdout.write("cancelled\n");

  await reload();
  app.emit("activate", {}, false);
  assert.equal(win.isVisible(), false);
  assert.ok(await verify());
  assert.ok(win.isVisible());
  process.stdout.write("resumed\n");

  win.close();
  await reload();
  process.stdout.write("open-thread\n");
  sendThread();
  assert.equal(win.isVisible(), false);
  assert.ok(await verify());
  assert.ok(win.isVisible());
  const target = await contents.executeJavaScript(
    "new Promise(resolve => window.okouDesktop.computer.subscribe(() => {}, resolve))",
  );
  assert.equal(target, "target");

  win.close();
  const closed = once(win, "closed");
  setStatus(503);
  contents.reload();
  await closed;
  assert.equal(BrowserWindow.getAllWindows().length, 0);
  process.stdout.write("hidden\n");
  app.emit("activate", {}, false);
}

function runChat(scenario) {
  let reloadStatus;
  const fail = (error) => {
    console.error(error);
    app.exit(1);
  };
  process.on("uncaughtException", fail);
  process.on("unhandledRejection", fail);
  app.setPath("appData", process.argv.at(-3));
  const { startDesktop } = require(path.join(process.argv.at(-1), "main.cjs"));
  let id = "first";
  let receive;
  const show = () => receive({ show: { id, settings: false } });
  const open = () =>
    receive({
      open: {
        id,
        config: {
          destination: origin,
          transfer: scenario === "restart" ? undefined : origin,
          userId: "user",
          orgId: scenario === "switch" ? "other" : "org",
        },
      },
    });
  const connect = (publish) => {
    receive = (message) => publish(JSON.stringify(message));
    return (command, payload) => {
      if (command === "reopen") return show();
      if (command === "chat-navigation-failed") {
        if (scenario === "refresh") process.stdout.write(payload + "\n");
        return;
      }
      if (command === "chat") {
        const reply = JSON.parse(payload);
        assert.equal(reply.id, id);
        process.stdout.write(reply.event + "\n");
        if (reply.event !== "ready") {
          assert.ok(["failed", "auth-failed"].includes(reply.event));
          return setImmediate(() => app.quit());
        }
        if (scenario === "host-stop") {
          receive({ close: { id } });
          return setImmediate(() => app.quit());
        }
        if (scenario === "replace" && id === "first") {
          receive({ close: { id } });
          id = "second";
          open();
          receive({ close: { id: "first" } });
          return;
        }
        show();
        return;
      }
      process.stdout.write(command + "\n");
      if (command === "start") {
        assert.equal(BrowserWindow.getAllWindows().length, 0);
        if (scenario !== "native") return open();
        // Repeated quit requests must share one native drain.
        app.quit();
        app.quit();
      }
      if (command === "shutdown") {
        assert.equal(BrowserWindow.getAllWindows().length, 0);
        setImmediate(() => receive({ drained: {} }));
      }
    };
  };
  app.once("web-contents-created", (_, contents) => {
    contents.session.protocol.handle("https", (request) => {
      // Hold an image open so the host stops us after verification but
      // before loadURL settles. Cancellation must not report a failure.
      if (request.url === origin + "pending") return new Promise(() => {});
      if (
        request.url !== origin &&
        request.url !== origin + "chats/current?panel=files"
      )
        return new Response(null, { status: 404 });
      if (reloadStatus === "network") return Response.error();
      if (reloadStatus)
        return new Response("<!doctype html>", {
          status: reloadStatus,
          headers: { "Content-Type": "text/html" },
        });
      assert.ok(app.dock.isVisible());
      const startup =
        {
          entry: '<script type="module" src="/missing.js"></script>',
          script: '<script>window.okouDesktop.failed("load")</script>',
          switch: '<script>window.okouDesktop.verify("user","other")</script>',
        }[scenario] ??
        '<script>window.okouDesktop.verify("user","org")</script>';
      return new Response(
        "<!doctype html>" +
          startup +
          (scenario === "host-stop" ? '<img src="/pending">' : ""),
        { headers: { "Content-Type": "text/html" } },
      );
    });
  });
  app.once("browser-window-focus", (_, win) => {
    setImmediate(async () => {
      assert.ok(app.dock.isVisible());
      assert.ok(Menu.getApplicationMenu().getMenuItemById("settings").enabled);
      if (scenario === "dock-quit") {
        win.close();
        assert.equal(win.isVisible(), false);
        app.quit();
        return;
      }
      if (scenario === "auth") {
        void win.webContents.executeJavaScript("window.okouDesktop.failed()");
        return;
      }
      if (scenario === "renderer") {
        win.webContents.once("render-process-gone", (_, details) => {
          console.error(
            "Test renderer exited",
            details.reason,
            details.exitCode,
          );
        });
        win.webContents.forcefullyCrashRenderer();
        return;
      }
      if (scenario === "refresh") {
        return checkRefresh(win, (status) => {
          reloadStatus = status;
        });
      }
      if (scenario === "reload") {
        return checkReload(
          win,
          (status) => {
            reloadStatus = status;
          },
          () => receive({ thread: { id, threadId: "target" } }),
        );
      }
      const contents = win.webContents;
      if (scenario === "activation") {
        await contents.executeJavaScript(`
          document.cookie = "session=old; Secure; Max-Age=3600";
          localStorage.setItem("theme", "dark");
          new Promise((resolve, reject) => {
            const request = indexedDB.open("chat");
            request.onsuccess = () => { request.result.close(); resolve(); };
            request.onerror = () => reject(request.error);
          });
        `);
        await contents.session.cookies.flushStore();
        contents.session.flushStorageData();
      } else if (scenario === "restart" || scenario === "switch") {
        const stored = await contents.executeJavaScript(`
          indexedDB.databases().then(dbs => ({
            chat: dbs.some(db => db.name === "chat"),
            cookies: document.cookie,
            theme: localStorage.getItem("theme")
          }))
        `);
        assert.deepEqual(stored, {
          chat: true,
          cookies: scenario === "restart" ? "session=old" : "",
          theme: "dark",
        });
      }
      await contents.executeJavaScript("window.draft = 'unsent'");
      if (scenario === "fullscreen") {
        await closeFullScreen(win, true);
        assert.ok(win.isVisible());
        await closeFullScreen(win, false);
      } else {
        win.close();
      }
      assert.equal(win.isVisible(), false);
      app.emit("activate", {}, false);
      assert.ok(win.isVisible());
      assert.deepEqual(BrowserWindow.getAllWindows(), [win]);
      assert.equal(await contents.executeJavaScript("window.draft"), "unsent");
      assert.ok(app.dock.isVisible());
      process.stdout.write("reopened\n");
      const items = Menu.getApplicationMenu().items[0].submenu.items;
      const quit = items.find((item) => item.label === "Quit Okou");
      assert.equal(quit.accelerator, "Command+Q");
      quit.click();
    });
  });
  startDesktop(connect).catch(fail);
}

if (process.argv.includes(__filename)) runChat(process.argv.at(-2));
module.exports = { checkActivation };
