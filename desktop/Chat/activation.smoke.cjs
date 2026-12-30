"use strict";

// PR-only host and page fixtures. Run the packaged main process on its real
// stdin/stdout pipe without a Clerk account, network access or GUI input.
const assert = require("node:assert/strict");
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const path = require("node:path");
const { createInterface } = require("node:readline");
const { app, BrowserWindow, Menu, session } = require("electron");
const origin = "https://chat.example.test/";

async function checkActivation(bundle) {
  await checkChat(bundle, "activation", 0, [
    "reopened",
    "native-menu",
    "quit-okou",
  ]);
  await checkChat(bundle, "dock-quit", 0, ["quit-okou"]);
  await checkChat(bundle, "host-stop", 0, []);
  await checkChat(bundle, "auth", 0, ["auth-failed"]);
  await checkChat(bundle, "renderer", 1, ["failed"]);
  await checkChat(bundle, "load", 1, ["failed"]);
}

async function checkChat(bundle, scenario, exitCode, expected) {
  const chat = spawn(process.execPath, [__filename, scenario, bundle], {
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
        transfer: origin,
        userId: "user",
        orgId: "org",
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
    } else if (line === "native-menu") {
      app.setActivationPolicy("regular");
      assert.ok(app.dock.isVisible());
    }
  }
  app.setActivationPolicy("regular");
  assert.equal((await finished)[0], exitCode, scenario);
  assert.deepEqual(events, ["prepare", "ready", ...expected], scenario);
  console.log("Chat", scenario, events);
}

function runChat(scenario) {
  let failLoad = false;
  process.on("uncaughtException", (error) => {
    console.error(error);
    app.exit(1);
  });
  app.whenReady().then(() => {
    session.fromPartition("okou-chat").protocol.handle("https", (request) => {
      // Hold an image open so the host stops us after verification but
      // before loadURL settles. Cancellation must not report a failure.
      if (request.url === origin + "pending") return new Promise(() => {});
      if (request.url !== origin) return new Response(null, { status: 404 });
      if (failLoad) return Response.error();
      assert.equal(app.dock.isVisible(), false);
      return new Response(
        '<!doctype html><script>window.okouDesktop.verify("user","org")</script>' +
          (scenario === "host-stop" ? '<img src="/pending">' : ""),
        { headers: { "Content-Type": "text/html" } },
      );
    });
  });
  app.once("browser-window-focus", (_, win) => {
    setImmediate(() => {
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
          console.error("Test renderer exited", details.reason, details.exitCode);
        });
        win.webContents.forcefullyCrashRenderer();
        return;
      }
      if (scenario === "load") {
        failLoad = true;
        win.webContents.reload();
        return;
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
