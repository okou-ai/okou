"use strict";

// PR runner only. Exercise the packaged preload, permissions and menus with a
// local fixture, without a workspace, account, server or real attachment.
const assert = require("node:assert/strict");
const { readFileSync, mkdtempSync } = require("node:fs");
const { once } = require("node:events");
const path = require("node:path");
const electron = require("electron");
const { checkActivation } = require("./activation.smoke.cjs");
const { app, BrowserWindow, Menu, nativeImage, clipboard } = electron;
const bundle = path.resolve(process.argv.at(-1));
const { installApplicationMenu } = require(
  path.join(bundle, "application-menu.cjs"),
);
const { installContextMenu } = require(path.join(bundle, "context-menu.cjs"));
const {
  accountRequest,
  configureNavigation,
  installAppLinks,
  canNavigate,
  settingsMenuItem,
} = require(path.join(bundle, "policy.cjs"));
const origin = "https://chat.example.test";
const page = `<!doctype html><style>body{margin:0}img{width:180px;transform-origin:0 0}</style>
<img src="/thumb.png" draggable="false">
<video controls playsinline></video>
<script>
const image = document.querySelector("img");
image.addEventListener("contextmenu", async e=>{
  e.preventDefault();
  const choice=await window.okouDesktop.contextMenu(["copyImage","saveImage","reveal"],{key:"original",name:"chart.png"});
  if(!choice) return;
  const original=location.origin+"/chart.png";
  const data=choice.action==="copyImage" ? new Uint8Array(await (await fetch(original)).arrayBuffer()) : original;
  window.finish(await choice.deliver(data));
});
</script>`;

// Bound each wait independently. CI caps the whole fixture, including startup.
const started = performance.now();
let watchdog;
function waitingFor(operation) {
  clearTimeout(watchdog);
  const since = performance.now();
  watchdog = setTimeout(() => {
    const now = performance.now();
    console.error(
      `Chat smoke timed out waiting for ${operation} (${Math.round(now - since)} ms waiting, ${Math.round(now - started)} ms total)`,
    );
    app.exit(1);
  }, 20_000);
}

async function checkNavigation(win) {
  const wc = win.webContents;
  const opened = [];
  const shell = { openExternal: async (url) => opened.push(url) };
  configureNavigation(wc, origin, {
    allowed: (url) => canNavigate(url, origin, null),
    preferences: wc.getLastWebPreferences(),
    shell,
  });
  installAppLinks(win, origin, () => true, {
    ipcMain: wc.ipc,
    shell,
  });
  const links = [
    origin + "/connectors?scope=remote-control&localAgent=mac&session=a%2Bb",
    origin + "/browsers/123",
    "https://example.org/page?q=1#section",
  ];
  waitingFor("navigation link setup");
  await wc.executeJavaScript(`
    const panel = document.body.appendChild(document.createElement("section"));
    const draft = panel.appendChild(document.createElement("textarea"));
    draft.value = "unsent";
    const link = panel.appendChild(document.createElement("a"));
    link.target = "_blank";
    link.rel = "noopener noreferrer";
  `);
  for (const url of links) {
    waitingFor(`navigation click on ${url}`);
    await wc.executeJavaScript(
      `link.href = ${JSON.stringify(url)}; link.click()`,
      true,
    );
  }
  const email = "mailto:join@example.org?subject=01234567&body=01234567";
  waitingFor("navigation email link setup");
  await wc.executeJavaScript(`
    link.style.cssText = "position:fixed;top:0;left:0;width:200px;height:50px";
    link.innerHTML = '<span style="display:block;height:100%">Open email</span>';
    link.href = ${JSON.stringify(email)};
    link.onclick = event => {
      if (event.isTrusted) window.okouDesktop.computer.open("logs");
    };
    true;
  `);
  // Both a reply and an Okou button can contain the same mailto URL.
  // Only a real click on the latter can reach the system.
  for (const marked of [false, true]) {
    waitingFor(`navigation synthetic click (marked=${marked})`);
    await wc.executeJavaScript(
      `
      link.toggleAttribute("data-mac-app-link", ${marked});
      link.click();
    `,
      true,
    );
    const input = { x: 35, y: 20, button: "left", clickCount: 1 };
    // Verification reveals the document asynchronously. Check the painted
    // hit target before sending the first native mouse event.
    waitingFor(`navigation link paint (marked=${marked})`);
    assert.ok(
      await wc.executeJavaScript(`
        new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() =>
          resolve(document.hasFocus() &&
            link.contains(document.elementFromPoint(${input.x}, ${input.y})))
        )))
      `),
    );
    const clicked = once(wc.ipc, "chat:open");
    wc.sendInputEvent({ ...input, type: "mouseDown" });
    wc.sendInputEvent({ ...input, type: "mouseUp" });
    waitingFor(`navigation chat:open (marked=${marked})`);
    await clicked;
    assert.deepEqual(opened, marked ? [...links, email] : links);
  }
  waitingFor("navigation link removal");
  await wc.executeJavaScript("link.remove()");
  assert.equal(wc.getURL(), origin + "/");
  waitingFor("navigation draft check");
  assert.equal(await wc.executeJavaScript("draft.value"), "unsent");
  console.log(
    "Web links and trusted app clicks preserved the original page and draft",
  );
}

async function checkWindowVisibility(wc) {
  waitingFor("window visibility subscription");
  await wc.executeJavaScript(`
    const visibility = [];
    const shown = Promise.withResolvers();
    const hidden = Promise.withResolvers();
    const stopWatching = window.okouDesktop.onWindowVisibilityChange(value => {
      visibility.push(value);
      if (value) shown.resolve(true);
      else if (visibility.length > 1) hidden.resolve(true);
    });
    true;
  `);
  wc.send("chat:visibility", true);
  waitingFor("window visibility shown");
  await wc.executeJavaScript("shown.promise");
  waitingFor("window visibility snapshot");
  assert.equal(
    await wc.executeJavaScript(`
      let snapshot;
      window.okouDesktop.onWindowVisibilityChange(value => { snapshot = value; })();
      snapshot;
    `),
    true,
  );
  wc.send("chat:visibility", false);
  waitingFor("window visibility hidden");
  await wc.executeJavaScript("hidden.promise");
  waitingFor("window visibility unsubscribe");
  assert.deepEqual(await wc.executeJavaScript("stopWatching(); visibility"), [
    false,
    true,
    false,
  ]);
}

async function checkSettingActivation(wc) {
  const sent = [];
  const record = (_, request) => sent.push(request);
  wc.ipc.on("chat:setting", record);
  const clickSetting = async (action) => {
    const marker = once(wc.ipc, "chat:open");
    const click = { x: 35, y: 20, button: "left", clickCount: 1 };
    wc.sendInputEvent({ ...click, type: "mouseDown" });
    wc.sendInputEvent({ ...click, type: "mouseUp" });
    waitingFor(`settings ${action} chat:open`);
    assert.equal((await marker)[1], "logs");
  };
  waitingFor("settings rename button setup");
  await wc.executeJavaScript(`
    const save = document.body.appendChild(document.createElement("button"));
    save.style.cssText = "position:fixed;top:0;left:0;width:120px;height:48px";
    save.dataset.macSetting = "saveChromeName";
    save.dataset.macProfile = "95460738-d1e0-443c-935b-47bdeedb4926";
    const rename = {action:save.dataset.macSetting,profileId:save.dataset.macProfile,profileName:"Work"};
    save.onclick = (event) => {
      computer.open("keepAwake");
      computer.applySetting({action:"goOnline"});
      computer.applySetting({...rename,profileId:"95460738-d1e0-443c-935b-47bdeedb4927"});
      computer.applySetting(rename);
      computer.applySetting(rename);
      if(event.isTrusted) computer.open("logs");
    };
    save.click();
  `);
  await clickSetting("rename");
  assert.deepEqual(sent, [
    {
      action: "saveChromeName",
      profileId: "95460738-d1e0-443c-935b-47bdeedb4926",
      profileName: "Work",
    },
  ]);
  sent.length = 0;
  waitingFor("settings reconnect button setup");
  await wc.executeJavaScript(`
    const reconnect = document.createElement("button");
    reconnect.style.cssText = save.style.cssText;
    reconnect.dataset.macSetting = "goOnline";
    save.replaceWith(reconnect);
    const attempts = [];
    reconnect.onclick = (event) => {
      attempts.push(computer.applySetting({action:"goOnline"}));
      if(event.isTrusted) attempts.push(computer.applySetting({action:"goOnline"}));
      if(event.isTrusted) computer.open("logs");
    };
    reconnect.click();
  `);
  await clickSetting("reconnect");
  waitingFor("settings reconnect results");
  const attempts = await wc.executeJavaScript("reconnect.remove(); attempts");
  wc.ipc.removeListener("chat:setting", record);
  assert.deepEqual(attempts, [false, true, false]);
  assert.deepEqual(sent, [{ action: "goOnline" }]);
}

const menuItem = (id) => Menu.getApplicationMenu().getMenuItemById(id);

async function checkApplicationMenu(win) {
  const wc = win.webContents;
  const update = installApplicationMenu(win, origin, {
    ready: () => true,
    settings: settingsMenuItem(() => wc.send("chat:settings")),
    canRetry: () => false,
    updates: () => assert.fail("Updates unavailable in preview"),
    quit: () => assert.fail("Unexpected quit"),
  });
  const connected = once(wc.ipc, "chat:menu-state");
  waitingFor("application menu subscription");
  await wc.executeJavaScript(`
    const menu = window.okouDesktop.applicationMenu;
    const actions = [];
    const onCommand = action => {
      actions.push(action);
      if (action === "toggleChatList") menu.setChatList("hidden");
      if (action === "closeTab") menu.setCanCloseTab(false);
    };
    void menu.subscribe(onCommand);
  `);
  waitingFor("application menu initial chat:menu-state");
  await connected;
  assert.equal(menuItem("newChat").enabled, true);
  assert.equal(menuItem("newProject").enabled, false);
  const capable = once(wc.ipc, "chat:menu-state");
  waitingFor("application menu project subscription");
  await wc.executeJavaScript(
    "void menu.subscribe(onCommand, {newProject:true});",
  );
  waitingFor("application menu project chat:menu-state");
  await capable;
  const visible = once(wc.ipc, "chat:menu-state");
  waitingFor("application menu setChatList");
  await wc.executeJavaScript('menu.setChatList("shown")');
  waitingFor("application menu shown chat:menu-state");
  await visible;
  assert.equal(menuItem("toggleChatList").label, "Hide Chat List");
  assert.equal(menuItem("updates").enabled, false);
  update({ canCheckForUpdates: true });
  assert.equal(menuItem("updates").enabled, true);
  const hidden = once(wc.ipc, "chat:menu-state");
  assert.ok(!menuItem("searchWorkspace").accelerator);
  for (const id of ["newChat", "newProject", "toggleChatList"]) {
    assert.ok(!menuItem(id).accelerator);
  }
  const commands = [
    "newChat",
    "newProject",
    "searchWorkspace",
    "showShortcuts",
    "toggleChatList",
  ];
  for (const id of commands) {
    assert.ok(menuItem(id).enabled, id);
    menuItem(id).click();
  }
  waitingFor("application menu hidden chat:menu-state");
  await hidden;
  waitingFor("application menu action results");
  assert.deepEqual(await wc.executeJavaScript("actions"), commands);
  assert.equal(menuItem("toggleChatList").label, "Show Chat List");

  const navigated = once(wc, "did-navigate-in-page");
  waitingFor("application menu pushState");
  await wc.executeJavaScript(
    'history.pushState({}, "", "/chats/example?view=all#notes")',
  );
  waitingFor("application menu did-navigate-in-page to chat");
  await navigated;
  const copy = menuItem("copyLink");
  assert.ok(!copy.accelerator);
  waitingFor("application menu copy link");
  await copy.click();
  waitingFor("application menu clipboard text");
  assert.equal(
    await clipboard.readText(),
    origin + "/chats/example?view=all#notes",
  );
  const close = menuItem("close");
  assert.equal(close.label, "Return Home");
  const back = once(wc, "did-navigate-in-page");
  close.click();
  waitingFor("application menu did-navigate-in-page to home");
  await back;
  assert.equal(wc.getURL(), origin + "/");
  assert.equal(close.label, "Close Window");
  const tabs = once(wc.ipc, "chat:menu-state");
  waitingFor("application menu Home with another tab");
  await wc.executeJavaScript("menu.setCanCloseTab(true)");
  await tabs;
  assert.equal(close.label, "Close Tab");
  const lastTab = once(wc.ipc, "chat:menu-state");
  waitingFor("Command-W closes a tab on Home");
  wc.sendInputEvent({ type: "keyDown", keyCode: "W", modifiers: ["meta"] });
  wc.sendInputEvent({ type: "keyUp", keyCode: "W", modifiers: ["meta"] });
  await lastTab;
  assert.deepEqual(await wc.executeJavaScript("actions"), [
    ...commands,
    "closeTab",
  ]);
  assert.equal(close.label, "Close Window");
  const closeWindow = once(win, "close");
  win.once("close", (event) => event.preventDefault());
  waitingFor("File menu closes the window on the sole Home tab");
  close.click();
  await closeWindow;
  waitingFor("application menu draft check");
  assert.equal(await wc.executeJavaScript("draft.value"), "unsent");

  const popup = new BrowserWindow({ show: false });
  const focused = once(popup, "focus");
  popup.show();
  waitingFor("application menu popup focus");
  await focused;
  assert.equal(menuItem("newChat").enabled, false);
  assert.equal(menuItem("newProject").enabled, false);
  assert.equal(copy.enabled, false);
  assert.equal(menuItem("refresh").enabled, false);
  const closed = once(popup, "closed");
  close.click();
  waitingFor("application menu popup closed");
  await closed;
  if (!win.isFocused()) {
    const refocused = once(win, "focus");
    win.focus();
    waitingFor("application menu chat window focus");
    await refocused;
  }
  assert.ok(menuItem("refresh").enabled);
  console.log("Chat menu follows the page, chat list and focused window");
}

async function checkSettings(wc) {
  const item = menuItem("settings");
  assert.equal(item.label, "Settings…");
  assert.equal(item.accelerator, "Command+,");
  // executeJavaScript can run before pending webContents.send messages.
  // Capture each result at a marker on the same IPC stream as the menu.
  const actions = [];
  const clicked = Promise.withResolvers();
  const record = (_event, action) => {
    actions.push(action);
    if (action === "logs") clicked.resolve();
  };
  wc.ipc.on("chat:open", record);
  item.click();
  item.click();
  waitingFor("settings subscription");
  await wc.executeJavaScript(`
    const computer = window.okouDesktop.computer;
    const events = [];
    const snapshots = { cold: Promise.withResolvers(), warm: Promise.withResolvers() };
    const unsubscribe = computer.subscribe(
      state => events.push(state.name),
      phase => snapshots[phase].resolve(events.slice()),
      () => events.push("settings")
    );
    computer.open("keepAwake");
  `);
  wc.send("chat:computer", { name: "Mac" });
  wc.send("chat:thread", "cold");
  waitingFor("settings cold snapshot");
  assert.deepEqual(await wc.executeJavaScript("snapshots.cold.promise"), [
    "Mac",
    "settings",
  ]);
  item.click();
  wc.send("chat:thread", "warm");
  waitingFor("settings warm snapshot");
  assert.deepEqual(await wc.executeJavaScript("snapshots.warm.promise"), [
    "Mac",
    "settings",
    "settings",
  ]);
  waitingFor("settings draft check");
  assert.equal(await wc.executeJavaScript("draft.value"), "unsent");
  waitingFor("settings click handler setup");
  await wc.executeJavaScript(`
    unsubscribe();
    computer.open("keepAwake");
    document.addEventListener("click", () => {
      computer.open("allowSleep");
      computer.open("keepAwake");
      computer.open("logs");
    }, {once: true});
  `);
  const click = { x: 50, y: 90, button: "left", clickCount: 1 };
  wc.sendInputEvent({ ...click, type: "mouseDown" });
  wc.sendInputEvent({ ...click, type: "mouseUp" });
  // The final non-mutating request delimits the entire click, including
  // any extra preference changes accidentally sent by the renderer.
  waitingFor("settings chat:open (logs)");
  await clicked.promise;
  wc.ipc.removeListener("chat:open", record);
  assert.deepEqual(actions, ["allowSleep", "logs"]);
  await checkSettingActivation(wc);
  console.log(
    "Settings handles cold and warm opens, preserves the draft and requires a click for local changes",
  );
}

async function checkAccountMenu(wc) {
  const requests = [];
  const record = (_, action, target) => {
    requests.push(accountRequest(action, "org_A", target));
  };
  wc.ipc.on("chat:account", record);
  waitingFor("account menu setup");
  await wc.executeJavaScript(`
    const account = window.okouDesktop.manageAccount;
    account("signOut");
    const entry = document.createElement("button");
    entry.setAttribute("role", "menuitem");
    entry.dataset.macAccount = "org_B";
    entry.style.cssText = "position:fixed;top:0;left:0;width:120px;height:50px";
    document.body.append(entry);
    entry.onclick = () => account("switchWorkspace", "org_B");
    entry.click();
    entry.onclick = () => {
      if (entry.dataset.macAccount === "org_B") {
        account("switchWorkspace", "org_C");
        account("switchWorkspace", "org_B");
        entry.dataset.macAccount = "signOut";
      } else {
        account("signOut");
      }
      account("signOut");
      window.okouDesktop.computer.open("logs");
    };
    true;
  `);
  for (let i = 0; i < 2; i++) {
    const marker = once(wc.ipc, "chat:open");
    const click = { x: 50, y: 20, button: "left", clickCount: 1 };
    wc.sendInputEvent({ ...click, type: "mouseDown" });
    wc.sendInputEvent({ ...click, type: "mouseUp" });
    waitingFor(`account menu chat:open after click ${i + 1}`);
    assert.equal((await marker)[1], "logs");
  }
  wc.ipc.removeListener("chat:account", record);
  waitingFor("account menu entry removal");
  await wc.executeJavaScript("entry.remove()");
  assert.deepEqual(requests, [
    {
      action: "switchWorkspace",
      currentOrgId: "org_A",
      organizationId: "org_B",
    },
    { action: "signOut", currentOrgId: "org_A" },
  ]);
  console.log(
    "Each real menu click sends only the selected Mac account action",
  );
}

async function checkIdle(wc, id, expected) {
  const idle = once(wc.ipc, "chat:idle");
  wc.send("chat:check", id);
  waitingFor(`idle refresh chat:idle ${id}`);
  const [, request, safe] = await idle;
  assert.equal(request, id);
  assert.equal(safe, expected);
}

async function checkRefresh(wc) {
  const item = menuItem("refresh");
  assert.equal(item.accelerator, "Command+R");
  waitingFor("idle refresh setup");
  await wc.executeJavaScript(`
    const guide = document.body.appendChild(document.createElement("div"));
    guide.setAttribute("role", "dialog");
    guide.hidden = true;
    window.okouDesktop.onRefreshCheck(async () => draft.value === "");
    true;
  `);
  await checkIdle(wc, 1, false);
  waitingFor("idle refresh clear draft");
  await wc.executeJavaScript('draft.value = ""');
  await checkIdle(wc, 2, true);
  waitingFor("idle refresh show dialog");
  await wc.executeJavaScript("guide.hidden = false");
  await checkIdle(wc, 3, false);
  waitingFor("idle refresh hide dialog");
  await wc.executeJavaScript("guide.hidden = true");
  await checkIdle(wc, 4, true);
  waitingFor("idle refresh edit draft");
  await wc.executeJavaScript('draft.value = "unsent"');
  await checkIdle(wc, 5, false);

  const loaded = once(wc, "did-finish-load");
  item.click();
  waitingFor("Command-R did-finish-load");
  await loaded;
  assert.equal(wc.getURL(), origin + "/");
  assert.ok(
    await wc.executeJavaScript('window.okouDesktop.verify("user", "org")'),
  );
  waitingFor("Command-R navigation type");
  assert.equal(
    await wc.executeJavaScript(
      "performance.getEntriesByType('navigation')[0].type",
    ),
    "reload",
  );
  console.log(
    "Command-R reloaded the current page while idle refresh was blocked",
  );
}

async function checkVideoFullscreen(win) {
  const wc = win.webContents;
  async function transition(event, script, userGesture) {
    const start = performance.now();
    const report = (operation) => {
      console.log(
        `Chat video ${operation} after ${Math.round(performance.now() - start)} ms`,
      );
    };
    const changed = once(win, event).then(() => report(event));
    waitingFor(`video fullscreen renderer ${script}`);
    await wc.executeJavaScript(script, userGesture);
    report(script);
    waitingFor(`video fullscreen window ${event}`);
    await changed;
  }
  await transition(
    "enter-full-screen",
    'document.querySelector("video").requestFullscreen()',
    true,
  );
  assert.equal(menuItem("fullscreen").label, "Exit Full Screen");
  assert.equal(menuItem("minimize").enabled, false);
  waitingFor("video fullscreen renderer fullscreenElement after entry");
  assert.equal(
    await wc.executeJavaScript("document.fullscreenElement?.tagName"),
    "VIDEO",
  );
  await transition("leave-full-screen", "document.exitFullscreen()", false);
  assert.equal(menuItem("fullscreen").label, "Enter Full Screen");
  waitingFor("video fullscreen renderer fullscreenElement after exit");
  assert.equal(await wc.executeJavaScript("document.fullscreenElement"), null);
  console.log("Chat video entered and exited fullscreen");
}

async function run() {
  waitingFor("Electron app readiness");
  await app.whenReady();
  await checkActivation(bundle, waitingFor);
  const win = new BrowserWindow({
    width: 800,
    height: 600,
    webPreferences: {
      preload: path.join(bundle, "preload.cjs"),
      additionalArguments: ["--okou-origin=" + origin],
      sandbox: true,
      contextIsolation: true,
      nodeIntegration: false,
      devTools: false,
      partition: "chat-menu-test",
    },
  });
  const wc = win.webContents;
  const pixels = Buffer.alloc(1600 * 1440 * 4, 255);
  pixels.fill(64, 0, 3);
  const original = nativeImage.createFromBitmap(pixels, {
    width: 1600,
    height: 1440,
  });
  const png = original.toPNG();
  wc.session.protocol.handle("https", (request) => {
    if (request.url === origin + "/")
      return new Response(page, { headers: { "Content-Type": "text/html" } });
    return new Response(
      request.url.endsWith("/thumb.png")
        ? original.resize({ width: 180 }).toPNG()
        : png,
      { headers: { "Content-Type": "image/png" } },
    );
  });
  let choose;
  let popupCount = 0;
  const testMenu = {
    buildFromTemplate(template) {
      const native = Menu.buildFromTemplate(template);
      return {
        popup(options) {
          popupCount++;
          if (choose) {
            // Activate native menu items deterministically without an OS-wide
            // input grant. The last gesture opens the actual system popup.
            const item = native.items.find((item) => item.label === choose);
            assert.ok(item, choose);
            item.click();
            options.callback();
            return;
          }
          assert(native.items.some((item) => item.label === "Show in Finder"));
          native.once("menu-will-show", () => {
            console.log(
              `Native image menu opened with Finder after save (${Math.round(performance.now() - started)} ms total)`,
            );
            waitingFor("native image menu dismissal");
            setImmediate(() => native.closePopup(win));
          });
          native.popup({
            ...options,
            callback: () => setImmediate(() => app.exit(0)),
          });
        },
      };
    },
  };
  installContextMenu(win, origin, () => true, {
    app,
    clipboard,
    Menu: testMenu,
    ClipboardItem: electron.ClipboardItem,
    dialog: electron.dialog,
  });
  wc.ipc.handle("chat:verify", () => true);
  waitingFor("chat fixture loadURL");
  await wc.loadURL(origin);
  assert.ok(
    await wc.executeJavaScript('window.okouDesktop.verify("user", "org")'),
  );
  if (!win.isFocused()) {
    waitingFor("verified chat window focus");
    const focused = once(win, "focus");
    win.focus();
    await focused;
  }
  wc.focus();
  await checkWindowVisibility(wc);
  await checkNavigation(win);
  await checkApplicationMenu(win);
  await checkSettings(wc);
  await checkAccountMenu(wc);
  await checkRefresh(wc);
  await checkVideoFullscreen(win);
  const js = (source) => wc.executeJavaScript(source);
  waitingFor("image decode and paint");
  await js(
    "image.decode().then(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve(true)))))",
  );
  function click(x, ctrl = false) {
    const pos = {
      x,
      y: 90,
      button: ctrl ? "left" : "right",
      clickCount: 1,
      modifiers: ctrl ? ["control"] : [],
    };
    wc.sendInputEvent({ ...pos, type: "mouseDown" });
    wc.sendInputEvent({ ...pos, type: "mouseUp" });
  }
  waitingFor("image synthetic contextmenu dispatch");
  await js('image.dispatchEvent(new MouseEvent("contextmenu",{bubbles:true}))');
  const contextMenu = once(wc, "context-menu");
  click(650);
  waitingFor("image background context-menu");
  await contextMenu;
  assert.equal(popupCount, 0);
  const output = path.join(
    mkdtempSync(path.join(app.getPath("temp"), "okou-test-")),
    "chart.png",
  );
  wc.session.on("will-download", (_, item) => {
    assert.ok(item.getSaveDialogOptions().defaultPath.endsWith("chart.png"));
    item.setSavePath(output);
  });
  for (const zoom of [false, true]) {
    if (zoom) {
      waitingFor("image zoom and pan paint");
      await js(
        'image.style.transform="translate(-40px,-35px) scale(2)"; new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve(true))))',
      );
    }
    const ctrl = zoom && process.platform === "darwin";
    console.log(
      ctrl
        ? "Control-click on zoomed and panned image"
        : "Right-click on image",
    );
    choose = "Copy Image";
    waitingFor("image copy result setup");
    await js("window.result=new Promise(r=>window.finish=r);true");
    click(110, ctrl);
    waitingFor("image copy delivery to renderer");
    assert.equal(await js("window.result"), true);
    waitingFor("image clipboard read");
    const [copied] = await clipboard.read();
    // AppKit publishes PNG and TIFF aliases for the same image. Reject any
    // additional representation, including HTML, text or a Chromium source URL.
    const expected = ["image/png"];
    if (process.platform === "darwin") {
      expected.push(
        'electron application/osclipboard;format="Apple PNG pasteboard type"',
        'electron application/osclipboard;format="NeXT TIFF v4.0 pasteboard type"',
      );
    }
    assert.deepEqual([...copied.types].sort(), expected.sort());
    waitingFor("image clipboard PNG bytes");
    const bytes = await (await copied.getType("image/png")).arrayBuffer();
    const pasted = nativeImage.createFromBuffer(Buffer.from(bytes));
    assert.deepEqual(pasted.getSize(), original.getSize());
    assert(pasted.toBitmap().equals(original.toBitmap()));
    choose = "Save Image As…";
    const download = once(wc.session, "will-download");
    click(110, ctrl);
    waitingFor("image save will-download");
    const [, item] = await download;
    waitingFor("image save download done");
    const [, state] = await once(item, "done");
    assert.equal(state, "completed");
    assert(readFileSync(output).equals(png));
    console.log("Clipboard pixels and saved bytes match the full original");
  }
  choose = undefined;
  waitingFor("native image popup menu-will-show");
  click(110);
}
app.enableSandbox();
run().catch((error) => {
  console.error(error);
  app.exit(1);
});
