"use strict";

// PR-only host and page fixtures. Run the packaged main process on its real
// stdin/stdout pipe without a Clerk account, network access or GUI input.
const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const { mkdtempSync, rmSync } = require("node:fs");
const path = require("node:path");
const { createInterface } = require("node:readline");
const { app, BrowserWindow, ipcMain, Menu } = require("electron");
const origin = "https://chat.example.test/";

async function checkActivation(bundle, waitingFor) {
  const profile = mkdtempSync(path.join(app.getPath("temp"), "okou-chat-"));
  const check = (scenario, exitCode, expected) => {
    waitingFor(`activation (${scenario}) child output and exit`);
    return checkChat(bundle, profile, scenario, exitCode, expected);
  };
  try {
    const events = ["ready", "reopened", "native-menu", "quit-okou"];
    await check("activation", 0, events);
    await check("restart", 0, events);
    await check("switch", 0, events);
    await check("script", 1, ["failed"]);
    await check("entry", 1, ["failed"]);
    await check("dock-quit", 0, ["ready", "quit-okou"]);
    await check("host-stop", 0, ["ready"]);
    await check("auth", 0, ["ready", "auth-failed"]);
    await check("renderer", 1, ["ready", "failed"]);
    await check("load", 1, ["ready", "failed"]);
    await check("reload", 1, [
      "ready",
      "cancelled",
      "resumed",
      "open-thread",
      "hidden",
      "failed",
    ]);
  } finally {
    rmSync(profile, { recursive: true, force: true });
  }
}

async function checkChat(bundle, profile, scenario, exitCode, expected) {
  const args = [__filename, profile, scenario, bundle];
  const chat = spawn(process.execPath, args, {
    stdio: ["pipe", "pipe", "inherit"],
  });
  const finished = once(chat, "close");
  const events = [];
  for await (const line of createInterface({ input: chat.stdout })) {
    if (line === "focus") continue;
    events.push(line);
    if (line === "prepare") {
      const config = {
        destination: origin,
        transfer: scenario === "restart" ? undefined : origin,
        userId: "user",
        orgId: scenario === "switch" ? "other" : "org",
      };
      chat.stdin.write(JSON.stringify(config) + "\n");
    } else if (line === "ready") {
      if (scenario === "host-stop") {
        chat.stdin.end();
        continue;
      }
      app.setActivationPolicy("accessory");
      assert.equal(app.dock.isVisible(), false);
      chat.stdin.write("chat-menu\nshow\n");
    } else if (line === "reopened") {
      chat.stdin.write("native-menu\n");
    } else if (line === "open-thread") {
      chat.stdin.write('{"threadId":"target"}\nshow\n');
    } else if (line === "hidden") {
      chat.stdin.write("show\n");
    } else if (line === "native-menu") {
      app.setActivationPolicy("regular");
      assert.ok(app.dock.isVisible());
    }
  }
  app.setActivationPolicy("regular");
  assert.equal((await finished)[0], exitCode, scenario);
  assert.deepEqual(events, ["prepare", ...expected], scenario);
  console.log("Chat", scenario, events);
}

async function checkReload(win, setStatus) {
  const contents = win.webContents;
  const reload = () => {
    const loaded = once(contents, "did-finish-load");
    contents.reload();
    return loaded;
  };
  const verify = () =>
    contents.executeJavaScript('window.okouDesktop.verify("user","org")');
  const original = win.getWindowButtonPosition();
  const moved = once(ipcMain, "chat:workspace-titlebar");
  await contents.executeJavaScript(
    "window.okouDesktop.setWorkspaceTitlebar(true)",
  );
  await moved;
  assert.deepEqual(win.getWindowButtonPosition(), { x: 29, y: 30 });
  setStatus(200);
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
  const commands = createInterface({ input: process.stdin });
  process.stdout.write("open-thread\n");
  for await (const line of commands) {
    if (line === "show") break;
  }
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
}

function runChat(scenario) {
  let failLoad = false;
  let reloadStatus;
  const fail = (error) => {
    console.error(error);
    app.exit(1);
  };
  process.on("uncaughtException", fail);
  process.on("unhandledRejection", fail);
  app.setPath("appData", process.argv.at(-3));
  app.once("web-contents-created", (_, contents) => {
    contents.session.protocol.handle("https", (request) => {
      // Hold an image open so the host stops us after verification but
      // before loadURL settles. Cancellation must not report a failure.
      if (request.url === origin + "pending") return new Promise(() => {});
      if (request.url !== origin) return new Response(null, { status: 404 });
      if (failLoad) return Response.error();
      if (reloadStatus)
        return new Response("<!doctype html>", {
          status: reloadStatus,
          headers: { "Content-Type": "text/html" },
        });
      assert.equal(app.dock.isVisible(), false);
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
      if (scenario === "load") {
        failLoad = true;
        win.webContents.reload();
        return;
      }
      if (scenario === "reload") {
        return checkReload(win, (status) => {
          reloadStatus = status;
        });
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
      win.close();
      assert.equal(win.isVisible(), false);
      app.emit("activate", {}, false);
      assert.ok(win.isVisible());
      assert.deepEqual(BrowserWindow.getAllWindows(), [win]);
      createInterface({ input: process.stdin }).once("line", (command) => {
        assert.equal(command, "native-menu");
        assert.equal(app.dock.isVisible(), false);
        const items = Menu.getApplicationMenu().items[0].submenu.items;
        const quit = items.find((item) => item.label === "Quit Okou");
        assert.equal(quit.accelerator, "Command+Q");
        quit.click();
      });
      process.stdout.write("reopened\n");
    });
  });
  require(path.join(process.argv.at(-1), "main.cjs"));
}

if (process.argv.includes(__filename)) runChat(process.argv.at(-2));
module.exports = { checkActivation };
