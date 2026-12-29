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
  const chat = spawn(process.execPath, [__filename, bundle], {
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
  assert.equal((await finished)[0], 0);
  assert.deepEqual(events, [
    "prepare",
    "ready",
    "reopened",
    "native-menu",
    "closed",
  ]);
  console.log(
    "Chat exchanged Dock ownership, reopened the same window and quit independently",
  );
}

function runChat() {
  process.on("uncaughtException", (error) => {
    console.error(error);
    app.exit(1);
  });
  app.whenReady().then(() => {
    session.fromPartition("okou-chat").protocol.handle("https", (request) => {
      if (request.url !== origin) return new Response(null, { status: 404 });
      assert.equal(app.dock.isVisible(), false);
      return new Response(
        '<!doctype html><script>window.okouDesktop.verify("user","org")</script>',
        { headers: { "Content-Type": "text/html" } },
      );
    });
  });
  app.once("browser-window-focus", (_, win) => {
    setImmediate(() => {
      assert.ok(app.dock.isVisible());
      assert.ok(Menu.getApplicationMenu().getMenuItemById("settings").enabled);
      win.close();
      assert.equal(win.isVisible(), false);
      app.emit("activate", {}, false);
      assert.ok(win.isVisible());
      assert.deepEqual(BrowserWindow.getAllWindows(), [win]);
      createInterface({ input: process.stdin }).once("line", (command) => {
        assert.equal(command, "native-menu");
        assert.equal(app.dock.isVisible(), false);
        const items = Menu.getApplicationMenu().items[0].submenu.items;
        items.find((item) => item.label === "Quit Chat").click();
      });
      process.stdout.write("reopened\n");
    });
  });
  require(path.join(process.argv.at(-1), "main.cjs"));
}

if (process.argv.includes(__filename)) runChat();
module.exports = { checkActivation };
