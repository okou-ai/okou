"use strict";
const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const { test } = require("node:test");
const {
  accountRequest,
  approvalPopupBounds,
  approvalRequest,
  computerRequest,
  settingRequest,
  connectorHandoff,
  configureNavigation,
  installAppLinks,
  canOpenExternal,
  isApprovalActionURL,
  secure,
  trustedFrame,
  permissionRequestHandler,
  previewAPI,
  canNavigate,
  commandWAction,
  acceptsIdentity,
  watchChatPage,
  isNewVersion,
  canRefresh,
} = require("./policy.cjs");

const origin = "https://app.okou.ai";
const deviceLink = "http://192.168.4.1/";
const externalLinks = [
  deviceLink,
  "http://device.local:8080/setup?step=1#network",
  "https://example.org/path?q=a%20b#details",
];
const appLinks = [
  "mailto:contact@example.org",
  "mailto:join+test@example.org?subject=01234567&body=01234567",
  "sms:+14155550186",
  "sms:+14155550186?body=01234567",
  "slack://open",
  "slack://open?team=T123",
  "slack://channel?team=T123&id=C456",
  "discord://-/channels/123456789012345678",
];
const blockedLinks = [
  "http://user@192.168.4.1/",
  "http://:password@device.local/",
  "https://user:password@example.org/",
  "file:///tmp/file",
  ...appLinks,
  "javascript:void(0)",
  "data:text/plain,example",
  "not a URL",
];

function chatPage(t) {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const contents = new EventEmitter();
  contents.getURL = () => contents.mainFrame.url;
  const start = () =>
    contents.emit("did-start-navigation", { isMainFrame: true });
  const commit = (status = 200) => {
    contents.mainFrame = { url: origin };
    contents.emit("did-navigate", {}, origin, status);
    return { sender: contents, senderFrame: contents.mainFrame };
  };
  const failures = [];
  const causes = [];
  const retries = [];
  const page = watchChatPage(
    contents,
    origin,
    { userId: "user", orgId: "org" },
    () => {},
    (reason, cause, retry) => {
      failures.push(reason);
      causes.push(cause);
      if (retry) retries.push(retry);
    },
  );
  start();
  const first = commit();
  assert.ok(page.verify(first, "user", "org"));
  return { contents, page, start, commit, first, failures, causes, retries };
}

test("every full navigation gets its own verification deadline", (t) => {
  const { contents, page, start, commit, first, failures } = chatPage(t);
  contents.emit("did-start-navigation", { isMainFrame: false });
  contents.emit("did-start-navigation", {
    isMainFrame: true,
    isSameDocument: true,
  });
  t.mock.timers.tick(61_000);
  assert.ok(page.ready());
  start();
  assert.equal(page.ready(), false);
  assert.equal(page.verify(first, "user", "org"), false);
  page.failed(first);
  t.mock.timers.tick(59_999);
  start();
  contents.emit("did-fail-load", {}, -3, "", origin, true);
  contents.emit("did-fail-load", {}, -2, "", origin, false);
  const current = commit();
  contents.emit("did-finish-load");
  assert.equal(page.verify(first, "user", "org"), false);
  page.failed(first);
  t.mock.timers.tick(59_999);
  assert.deepEqual(failures, []);
  t.mock.timers.tick(1);
  assert.equal(page.verify(current, "user", "org"), false);
  page.failed(current);
  start();
  assert.equal(page.verify(commit(), "user", "org"), false);
  assert.deepEqual(failures, ["failed"]);
});

test("retry after a timeout still requires the original workspace", (t) => {
  const { page, contents, start, commit, failures, retries } = chatPage(t);
  const thread = origin + "/chats/current";
  contents.mainFrame.url = thread;
  start();
  const expired = commit();
  t.mock.timers.tick(60_000);
  const destinations = [];
  contents.loadURL = (url) => {
    destinations.push(url);
    start();
  };
  const retry = retries.shift();
  assert.ok(retry);
  retry();
  assert.deepEqual(destinations, [thread]);
  assert.equal(page.verify(expired, "user", "org"), false);
  assert.equal(page.verify(commit(), "user", "other"), false);
  assert.deepEqual(failures, ["failed", "auth-failed"]);
  assert.equal(retries.length, 0);
});

test("a renderer exit on the offline page ends recovery", (t) => {
  const { contents, start, commit, causes, retries } = chatPage(t);
  start();
  commit(503);
  const retry = retries.shift();
  assert.ok(retry);
  start();
  commit();
  contents.emit("render-process-gone");
  assert.deepEqual(causes, ["http=503", "renderer"]);
  assert.equal(retries.length, 0);
  contents.loadURL = () => assert.fail("A retired page cannot navigate");
  retry();
});

test("verified reloads cancel the deadline and preserve auth recovery", (t) => {
  const { page, start, commit, failures } = chatPage(t);
  start();
  const current = commit();
  assert.ok(page.verify(current, "user", "org"));
  t.mock.timers.tick(60_000);
  assert.ok(page.ready());
  page.failed(current);
  assert.equal(page.ready(), false);
  assert.deepEqual(failures, ["auth-failed"]);
});

test("a retired or stalled page cannot report a failure for its successor", (t) => {
  const { contents, page, start, commit, failures } = chatPage(t);
  start();
  const pending = commit();
  contents.emit("destroyed");
  t.mock.timers.tick(60_000);
  page.failed(pending);
  assert.equal(page.verify(pending, "user", "org"), false);
  assert.deepEqual(failures, []);
});

test("a missing entry script offers retry without refreshing credentials", (t) => {
  const { page, start, commit, failures } = chatPage(t);
  start();
  const current = commit();
  page.failed(current, "load");
  assert.deepEqual(failures, ["failed"]);
  assert.equal(page.verify(current, "user", "org"), false);
});

for (const [status, user, org] of [
  [503, "user", "org"],
  [200, "other", "org"],
  [200, "user", "other"],
]) {
  test(`reject reload with HTTP ${status}, ${user} and ${org}`, (t) => {
    const { page, start, commit, failures } = chatPage(t);
    start();
    assert.equal(page.verify(commit(status), user, org), false);
    assert.equal(page.ready(), false);
    assert.deepEqual(failures, [status === 503 ? "failed" : "auth-failed"]);
    t.mock.timers.tick(60_000);
    assert.deepEqual(failures, [status === 503 ? "failed" : "auth-failed"]);
  });
}

test("account changes are scoped to the verified workspace and one specific destination", () => {
  const current = "org_A";
  assert.deepEqual(accountRequest("switchWorkspace", current, "org_B"), {
    action: "switchWorkspace",
    currentOrgId: current,
    organizationId: "org_B",
  });
  assert.deepEqual(accountRequest("signOut", current), {
    action: "signOut",
    currentOrgId: current,
  });
  for (const target of [
    current,
    undefined,
    null,
    "org_",
    "user_B",
    "org_/file",
    "org_B\n",
    "org_" + "a".repeat(65),
    ["org_B"],
  ]) {
    assert.equal(accountRequest("switchWorkspace", current, target), null);
  }
  assert.equal(accountRequest("signOut", current, "org_B"), null);
  assert.equal(accountRequest("settings", current), null);
  assert.equal(computerRequest("switchWorkspace", "org_B"), null);
});

test("only the pending connector can return from the system browser", async () => {
  const opened = [];
  const handoff = connectorHandoff({
    openExternal: async (url) => {
      opened.push(url);
    },
  });
  const attemptId = "8811e9e3-91d2-4d3f-8ef2-b6b3fc03d097";
  const other = "d491cdec-75ed-4fee-af5d-a7991b430801";
  const url = "https://login.example.org/authorize?state=abc";
  const ticket = "X".repeat(43);
  for (const invalid of [...blockedLinks, deviceLink]) {
    assert.equal(await handoff.open(attemptId, invalid), "failed");
  }
  assert.equal(await handoff.open("invalid", url), "failed");
  const first = handoff.open(other, url);
  const current = handoff.open(attemptId, url);
  assert.deepEqual(opened, [url, url]);
  assert.equal(await first, null);
  handoff.cancel(other);
  assert.equal(handoff.receive({ attemptId: other, ticket }), false);
  assert.equal(handoff.receive({ attemptId, ticket: "invalid" }), false);
  assert.equal(handoff.active(), true);
  assert.equal(handoff.receive({ attemptId, ticket }), true);
  assert.equal(await current, ticket);
  assert.equal(handoff.receive({ attemptId, ticket }), false);
  assert.equal(handoff.active(), false);
  const cancelled = handoff.open(attemptId, url);
  handoff.cancel(attemptId);
  assert.equal(await cancelled, null);
  const navigated = handoff.open(other, url);
  handoff.reset();
  assert.equal(await navigated, null);
  assert.equal(handoff.receive({ attemptId: other, ticket }), false);
});

test("a failed connector launch and expiration both release the request", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const attemptId = "8811e9e3-91d2-4d3f-8ef2-b6b3fc03d097";
  const handoff = connectorHandoff({
    openExternal: async () => {
      throw new Error("unavailable");
    },
  });
  assert.equal(await handoff.open(attemptId, origin), "failed");
  assert.equal(handoff.active(), false);
  const waiting = connectorHandoff({ openExternal: async () => {} });
  const pending = waiting.open(attemptId, origin);
  t.mock.timers.tick(15 * 60_000);
  assert.equal(await pending, "expired");
  assert.equal(waiting.active(), false);
});

test("HTTP is only allowed for links handed off to the system browser", () => {
  const clerk = "https://clerk.okou.ai";
  for (const url of externalLinks) {
    assert.equal(canOpenExternal(url, origin), true, url);
    assert.equal(canNavigate(url, origin, clerk), false, url);
  }
  assert.equal(canOpenExternal(origin + "/chats/123", origin), false);
  for (const url of blockedLinks) {
    assert.equal(canOpenExternal(url, origin), false, url);
    assert.equal(secure(url), false, url);
  }
  for (const url of [
    deviceLink,
    "http://app.okou.ai",
    "http://clerk.okou.ai",
  ]) {
    assert.equal(secure(url), false, url);
    assert.equal(canNavigate(url, origin, clerk), false, url);
  }
});

test("only the configured top frame can complete sign-in or refresh", () => {
  const mainFrame = { url: origin + "/chats/123" };
  const sender = { mainFrame };
  const event = { sender, senderFrame: mainFrame };
  assert.equal(trustedFrame(event, sender, origin), true);
  assert.equal(
    trustedFrame({ ...event, senderFrame: { ...mainFrame } }, sender, origin),
    false,
  );
  assert.equal(trustedFrame(event, { mainFrame }, origin), false);
  for (const url of [
    origin + ".example.org",
    "http://app.okou.ai",
    "file:///tmp",
    "about:blank",
  ]) {
    mainFrame.url = url;
    assert.equal(trustedFrame(event, sender, origin), false);
  }
});
test("only the chat main frame can copy links and it cannot read the clipboard", async () => {
  const chat = {};
  const handle = permissionRequestHandler(chat, origin);
  const main = { isMainFrame: true, requestingUrl: origin + "/chats/123" };
  const write = "clipboard-sanitized-write";
  const request = (sender, permission, details) =>
    new Promise((resolve) => handle(sender, permission, resolve, details));

  assert.equal(await request(chat, write, main), true);
  assert.equal(await request(chat, "clipboard-read", main), false);
  assert.equal(await request({}, write, main), false);
  assert.equal(
    await request(chat, write, { ...main, isMainFrame: false }),
    false,
  );
  assert.equal(
    await request(chat, write, {
      ...main,
      requestingUrl: "https://clerk.okou.ai",
    }),
    false,
  );
});
test("the Clerk origin is navigable only within the initial handoff", () => {
  const clerk = "https://clerk.okou.ai";
  assert.equal(canNavigate(clerk + "/transfer", origin, clerk), true);
  assert.equal(canNavigate(origin, origin, clerk), true);
  assert.equal(canNavigate(clerk, origin, null), false);
  assert.equal(
    canNavigate("https://app.okou.ai@unrelated.test", origin, clerk),
    false,
  );
});
test("Command-W closes a main tab even on Home and ignores held keys", () => {
  const input = { type: "keyDown", meta: true, key: "w" };
  for (const path of ["/chats/123?panel=files", "/projects/123", "/"]) {
    const contents = { getURL: () => origin + path };
    assert.equal(commandWAction(input, contents, origin, true), "closeTab");
    assert.equal(
      commandWAction({ ...input, isAutoRepeat: true }, contents, origin, true),
      "ignore",
    );
  }
});
test("Without a closable tab Command-W returns home before a separate press closes chat", () => {
  const input = { type: "keyDown", meta: true, key: "w" };
  let url = origin + "/chats/123?panel=files#message";
  const contents = { getURL: () => url };
  assert.equal(commandWAction(input, contents, origin), "home");
  url = origin + "/";
  assert.equal(
    commandWAction({ ...input, isAutoRepeat: true }, contents, origin),
    "ignore",
  );
  assert.equal(commandWAction(input, contents, origin), "close");
  url = origin + "/settings";
  assert.equal(commandWAction(input, contents, origin), "home");
});
test("other shortcuts and the sign-in handoff keep their default behavior", () => {
  const input = { type: "keyDown", meta: true, key: "w" };
  const contents = { getURL: () => origin + "/chats/123" };
  for (const change of [
    { key: "q" },
    { type: "keyUp" },
    { meta: false },
    { shift: true },
    { alt: true },
    { control: true },
  ]) {
    assert.equal(
      commandWAction({ ...input, ...change }, contents, origin),
      null,
    );
  }
  const clerk = { getURL: () => "https://clerk.okou.ai/transfer" };
  assert.equal(commandWAction(input, clerk, origin, true), null);
});
test("a different account or workspace cannot reuse this window", () => {
  const config = { userId: "u", orgId: "a" };
  assert.equal(acceptsIdentity(config, "u", "a"), true);
  assert.equal(acceptsIdentity(config, "u", "b"), false);
  assert.equal(acceptsIdentity(config, "v", "a"), false);
});
test("the hidden window must still be idle and on a stale version when a check completes", () => {
  const html = '<meta name="okou-app-version" content="1.0.1">';
  assert.equal(isNewVersion(html, "1.0.0"), true);
  assert.equal(isNewVersion(html, "1.0.1"), false);
  assert.equal(isNewVersion("<html>Error</html>", "1.0.0"), false);
  const state = { now: 600000, hiddenSince: 0, visible: false, safe: true };
  assert.equal(canRefresh(state), true);
  assert.equal(canRefresh({ ...state, now: 599999 }), false);
  assert.equal(canRefresh({ ...state, visible: true }), false);
  assert.equal(canRefresh({ ...state, safe: false }), false);
});

test("preview access stays on the matching API and never follows external redirects", () => {
  const preview = "https://pr-7-app.omby.ai";
  const api = "https://okou-api-preview-pr-7.vm0.workers.dev";
  assert.equal(previewAPI(preview, api + "/api/auth/me"), true);
  for (const target of [
    api + "/",
    api + ".example.org/api/auth/me",
    "https://clerk.okou.ai/api/auth/me",
    api.replace("pr-7", "pr-8") + "/api/auth/me",
  ]) {
    assert.equal(previewAPI(preview, target), false);
  }
  assert.equal(previewAPI(origin, api + "/api/auth/me"), false);
});

test("the public API must serve the same preview over HTTPS", () => {
  const app = "https://pr-7-app.omby.ai";
  const auth = "https://pr-7-api.omby.ai/api/auth/me";
  assert.equal(previewAPI(app, auth), false);
  assert.equal(previewAPI(app, auth, true), true);
  assert.equal(
    previewAPI("https://pr-7-app-okou-app-preview.vm0.workers.dev", auth, true),
    true,
  );
  assert.equal(
    previewAPI(
      app,
      "https://okou-api-preview-pr-7.vm0.workers.dev/api/auth/me",
      true,
    ),
    true,
  );
  assert.equal(previewAPI(origin, auth, true), false);
  assert.equal(previewAPI("https://staging-app.omby.ai", auth, true), false);
  for (const target of [
    "https://pr-7-api.omby.ai/",
    "https://pr-7-api.omby.ai/api/../other",
    "https://pr-7-api.omby.ai.evil.example/api/auth/me",
    "https://pr-7-api.omby.ai:8000/api/auth/me",
    "https://user@pr-7-api.omby.ai/api/auth/me",
    "https://pr-8-api.omby.ai/api/auth/me",
    "http://pr-7-api.omby.ai/api/auth/me",
  ]) {
    assert.equal(previewAPI(app, target, true), false);
  }
});

test("Agent pop-outs require a device and a public session name", () => {
  const id = "95460738-d1e0-443c-935b-47bdeedb4926";
  assert.deepEqual(computerRequest("agent", id, "my_repo-2"), {
    action: "agent",
    deviceId: id,
    agentName: "my_repo-2",
  });
  for (const name of [undefined, ["one"], "t7", "t1b", "a".repeat(33), "x\n", "a/b"]) {
    assert.equal(computerRequest("agent", id, name), null);
  }
  assert.equal(computerRequest("agent", "other", "one"), null);
  assert.equal(computerRequest("desktop", id, "one"), null);
});

test("computer requests accept panel names or a single typed viewer target", () => {
  const id = "95460738-d1e0-443c-935b-47bdeedb4926";
  for (const action of ["desktop", "terminal"]) {
    assert.deepEqual(computerRequest(action, id), { action, deviceId: id });
    for (const invalid of [undefined, [id], {}, id + "\n", id + "/other", ""]) {
      assert.equal(computerRequest(action, invalid), null);
    }
  }
  for (const action of [
    "permissions",
    "chrome",
    "logs",
    "settings",
    "updates",
    "accessMenu",
    "installChrome",
    "keepAwake",
    "allowSleep",
    "enableAccessibility",
    "enableScreenRecording",
    "accessibilitySettings",
    "recordingSettings",
  ]) {
    assert.deepEqual(computerRequest(action), { action });
    assert.equal(computerRequest(action, id), null);
  }
  for (const action of [
    "show\nfailed",
    "signOut",
    "switchWorkspace",
    "grant",
    "exec",
    {},
    ["chrome"],
  ]) {
    assert.equal(computerRequest(action), null);
  }
});

test("only the settings channel accepts Chrome edits, stops and reconnects", () => {
  const profileId = "95460738-d1e0-443c-935b-47bdeedb4926";
  const save = {
    action: "saveChromeName",
    profileId,
    profileName: "🎾".repeat(40),
  };
  assert.deepEqual(settingRequest(save), save);
  for (const profileName of [
    "",
    " ",
    "\ninvalid",
    "a\tb",
    "🎾".repeat(41),
    4,
    undefined,
  ]) {
    assert.equal(settingRequest({ ...save, profileName }), null);
  }
  assert.equal(settingRequest({ ...save, profileId: "wrong" }), null);
  const stop = { action: "stopChromeProfile", profileId };
  assert.deepEqual(settingRequest(stop), stop);
  assert.equal(settingRequest({ ...stop, profileName: "Work" }), null);
  assert.equal(settingRequest({ action: stop.action }), null);
  for (const action of ["goOnline", "stopAllChrome", "revealChrome"]) {
    assert.deepEqual(settingRequest({ action }), { action });
    assert.equal(settingRequest({ action, profileId }), null);
    assert.equal(computerRequest(action), null);
  }
  assert.equal(computerRequest(save.action, profileId, save.profileName), null);
  assert.equal(computerRequest(save.action, profileId), null);
  assert.equal(computerRequest(stop.action, profileId), null);
  assert.equal(settingRequest({ action: "grant" }), null);
});

const { installContextMenu } = require("./context-menu.cjs");

test("only a terminal can target a specific shell on a specific computer", () => {
  const deviceId = "40000000-0000-4000-8000-000000000001";
  const sessionId = "40000000-0000-4000-8000-000000000002";
  assert.deepEqual(computerRequest("terminal", deviceId, sessionId), {
    action: "terminal",
    deviceId,
    sessionId,
  });
  assert.equal(computerRequest("terminal", deviceId, "unknown"), null);
  assert.equal(computerRequest("terminal", undefined, sessionId), null);
  assert.equal(computerRequest("desktop", deviceId, sessionId), null);
  assert.equal(computerRequest("logs", undefined, sessionId), null);
});

function navigation() {
  const opened = [];
  const chat = Object.assign(new EventEmitter(), {
    getURL: () => origin + "/chats/123",
    setWindowOpenHandler(handler) {
      this.open = handler;
    },
    session: {
      setPermissionCheckHandler(handler) {
        this.check = handler;
      },
      setPermissionRequestHandler(handler) {
        this.request = handler;
      },
    },
  });
  configureNavigation(chat, origin, {
    allowed: (url) => canNavigate(url, origin, null),
    preferences: { sandbox: true },
    shell: { openExternal: async (url) => opened.push(url) },
  });
  return { chat, opened };
}

test("separate links leave chat once, while navigation and sign-in stay in the app", () => {
  const { chat, opened } = navigation();
  const links = [
    origin + "/connectors?scope=remote-control&localAgent=mac&session=a%2Bb",
    origin + "/browsers/123",
    ...externalLinks,
  ];
  chat.emit("will-navigate", {
    url: origin + "/chats/456",
    preventDefault: assert.fail,
  });
  const popup = chat.open({ url: "about:blank" });
  assert.equal(popup.action, "allow");
  assert.equal(popup.overrideBrowserWindowOptions.webPreferences.sandbox, true);
  for (const url of [...links, ...blockedLinks]) {
    assert.equal(chat.open({ url }).action, "deny");
  }
  chat.getURL = () => "https://clerk.okou.ai/transfer";
  assert.equal(chat.open({ url: links[0] }).action, "deny");
  assert.deepEqual(opened, links);
});

test("navigation and redirects cannot invoke a native app", () => {
  const { chat, opened } = navigation();
  for (const url of appLinks) {
    for (const type of ["will-navigate", "will-redirect"]) {
      let blocked = false;
      chat.emit(type, {
        url,
        isMainFrame: true,
        preventDefault: () => {
          blocked = true;
        },
      });
      assert.ok(blocked, url);
    }
  }
  assert.deepEqual(opened, []);
});

function appWindow({ missing = false, response = 1 } = {}) {
  const opened = [],
    dialogs = [];
  const mainFrame = { url: origin + "/works" };
  const sender = { mainFrame };
  const win = { webContents: sender, isDestroyed: () => false };
  const event = { sender, senderFrame: mainFrame };
  let ready = true;
  const ipcMain = new EventEmitter();
  installAppLinks(win, origin, () => ready, {
    ipcMain,
    shell: {
      openExternal: async (url) => {
        opened.push(url);
        if (missing && !url.startsWith("https:")) throw new Error("No handler");
      },
    },
    dialog: {
      showMessageBox: async (_, options) => {
        dialogs.push(options);
        return { response };
      },
    },
  });
  const [open] = ipcMain.listeners("chat:app-link");
  return {
    opened,
    dialogs,
    open: (url, from = event) => open(from, url),
    event,
    revoke: () => {
      ready = false;
    },
  };
}

test("verified app links preserve recipients, codes, workspace and server", async () => {
  const w = appWindow();
  for (const url of appLinks) await w.open(url);
  assert.deepEqual(w.opened, appLinks);
  assert.deepEqual(w.dialogs, []);
});

test("app links reject other frames, unverified windows and unexpected actions", async () => {
  const w = appWindow();
  for (const url of [
    ...externalLinks,
    "file:///tmp/a",
    "tel:+14155550186",
    "javascript:void(0)",
    "mailto:contact@example.org?bcc=other@example.org",
    "mailto:contact@example.org?subject=01234567%0d%0a&body=01234567",
    "sms:+14155550186,+14155550187",
    "sms:+14155550186?body=01234567&send=true",
    "slack://open@elsewhere",
    "slack://settings",
    "slack://open?team=T123&team=T456",
    "slack://channel?team=T123&id=C456%2Fother",
    "discord://-/channels/18446744073709551616",
    "discord://-/channels/123/../settings",
  ])
    await w.open(url);
  await w.open("slack://open", { ...w.event, senderFrame: { url: origin } });
  await w.open("slack://open", { ...w.event, sender: {} });
  w.revoke();
  await w.open("slack://open");
  assert.deepEqual(w.opened, []);
  assert.deepEqual(w.dialogs, []);
});

test("a missing app offers a fixed web destination only on explicit acceptance", async () => {
  const w = appWindow({ missing: true, response: 0 });
  await w.open("sms:+14155550186?body=01234567");
  await w.open("mailto:join@example.org?subject=01234567&body=01234567");
  await w.open("slack://channel?team=T123&id=C456");
  await w.open("discord://-/channels/123456789012345678");
  assert.deepEqual(
    w.dialogs.map(({ buttons }) => buttons),
    [
      ["OK"],
      ["OK"],
      ["Open in Browser", "Cancel"],
      ["Open in Browser", "Cancel"],
    ],
  );
  assert.deepEqual(w.opened, [
    "sms:+14155550186?body=01234567",
    "mailto:join@example.org?subject=01234567&body=01234567",
    "slack://channel?team=T123&id=C456",
    "https://app.slack.com/client/T123/C456",
    "discord://-/channels/123456789012345678",
    "https://discord.com/channels/123456789012345678",
  ]);
  const cancelled = appWindow({ missing: true });
  await cancelled.open("slack://open");
  assert.deepEqual(cancelled.opened, ["slack://open"]);
});

test("only the chat main frame can enter fullscreen", async () => {
  const { chat } = navigation();
  for (const [sender, site, isMainFrame, allowed] of [
    [chat, origin, true, true],
    [chat, origin, false, false],
    [chat, "https://clerk.okou.ai", true, false],
    [{}, origin, true, false],
  ]) {
    const details = { isMainFrame, requestingUrl: site + "/chats/123" };
    assert.equal(
      chat.session.check(sender, "fullscreen", site, details),
      allowed,
    );
    const granted = await new Promise((resolve) =>
      chat.session.request(sender, "fullscreen", resolve, details),
    );
    assert.equal(granted, allowed);
  }
});

function chatWindow() {
  const mainFrame = { url: origin + "/chats/123" };
  const session = new EventEmitter();
  const handlers = new Map();
  const downloads = [],
    opened = [],
    writes = [],
    reveals = [],
    menus = [];
  const sender = Object.assign(new EventEmitter(), {
    session,
    mainFrame,
    ipc: { handle: (name, handler) => handlers.set(name, handler) },
    downloadURL: (url) => downloads.push(url),
  });
  const event = { sender, senderFrame: mainFrame };
  let ready = true;
  installContextMenu(
    { webContents: sender, isDestroyed: () => false },
    origin,
    () => ready,
    {
      Menu: {
        buildFromTemplate: (items) => ({
          popup: (options) => menus.push({ items, options }),
        }),
      },
      app: { getPath: () => "/downloads" },
      shell: {
        showItemInFolder: (p) => reveals.push(p),
        openExternal: async (url) => opened.push(url),
      },
      clipboard: {
        write: async (items) => writes.push(...items),
        writeText: async (text) => writes.push(text),
      },
      ClipboardItem: class {
        constructor(parts) {
          this.parts = parts;
        }
      },
    },
  );
  return {
    event,
    menus,
    downloads,
    opened,
    writes,
    reveals,
    setReady(value) {
      ready = value;
    },
    native(params) {
      sender.emit(
        "context-menu",
        {},
        { frame: mainFrame, editFlags: {}, ...params },
      );
    },
    menu: (actions, file, from = event) =>
      handlers.get("chat:menu")(from, actions, file),
    deliver: (id, value, from = event) =>
      handlers.get("chat:deliver")(from, id, value),
    choose(label) {
      const { items, options } = menus.at(-1);
      const item = items.find((i) => i.label === label);
      assert.ok(item, label);
      item.click();
      options.callback();
    },
  };
}

test("the link menu opens and copies the original HTTP or HTTPS URL", async () => {
  const w = chatWindow();
  w.setReady(false);
  w.native({ linkURL: deviceLink });
  w.setReady(true);
  w.native({ frame: { url: origin }, linkURL: deviceLink });
  for (const linkURL of blockedLinks) w.native({ linkURL });
  assert.equal(w.menus.length, 0);
  for (const linkURL of externalLinks) {
    const before = w.menus.length;
    w.native({ linkURL });
    assert.equal(w.menus.length, before + 1, linkURL);
    const { items } = w.menus.at(-1);
    assert.deepEqual(
      items.map((item) => item.label),
      ["Open Link in Browser", "Copy Link"],
    );
    await items[0].click();
    await items[1].click();
  }
  assert.deepEqual(w.opened, externalLinks);
  assert.deepEqual(w.writes, externalLinks);
  assert.deepEqual(w.downloads, []);
});

test("only verified main-frame targets have a menu; editing overrides links and selections", async () => {
  const w = chatWindow();
  w.setReady(false);
  w.native({ isEditable: true });
  assert.equal(w.menu(["copyReply"]), undefined);
  w.setReady(true);
  w.native({ frame: { url: origin }, linkURL: "https://example.org/" });
  w.native({ linkURL: origin + "/chats/123" });
  w.native({ mediaType: "image", linkURL: "https://example.org/x" });
  w.native({});
  assert.equal(
    w.menu(["copyReply"], undefined, {
      ...w.event,
      senderFrame: { url: origin },
    }),
    undefined,
  );
  await w.menu([
    "constructor",
    "-",
    "toString",
    "inspectElement",
    "openFile",
    "copyImage",
  ]);
  assert.equal(w.menus.length, 0);
  w.native({ selectionText: "word", editFlags: { canCopy: true } });
  assert.deepEqual(
    w.menus.at(-1).items.map((i) => i.role ?? i.label),
    ["copy", "Look Up"],
  );
  w.native({
    isEditable: true,
    selectionText: "secret",
    linkURL: deviceLink,
    editFlags: {
      canCopy: false,
      canCut: false,
      canUndo: true,
      canRedo: false,
      canPaste: true,
      canSelectAll: true,
    },
  });
  assert.deepEqual(
    w.menus
      .at(-1)
      .items.filter((i) => i.role)
      .map((i) => [i.role, i.enabled]),
    [
      ["undo", true],
      ["redo", false],
      ["cut", false],
      ["copy", false],
      ["paste", true],
      ["pasteAndMatchStyle", true],
      ["selectAll", true],
    ],
  );
});

test("copy is bound to a native choice, one delivery and one page", async () => {
  const w = chatWindow();
  const file = { key: "artifact-42", name: "chart.png" };
  const menu = w.menu(["-", "copyImage", "-", "openFile", "reveal", "-"], file);
  assert.deepEqual(
    w.menus[0].items.map((i) => i.label ?? i.type),
    ["Copy Image", "separator", "Open in Preview"],
  );
  w.choose("Copy Image");
  const choice = await menu;
  const bytes = new Uint8Array([137, 80, 78, 71]);
  assert.equal(
    await w.deliver(choice.ticket, bytes, { ...w.event, senderFrame: null }),
    false,
  );
  assert.equal(await w.deliver(choice.ticket, bytes), true);
  assert.equal(await w.deliver(choice.ticket, bytes), false);
  const [image] = w.writes;
  assert.deepEqual(Object.keys(image.parts), ["image/png"]);
  assert.deepEqual(
    new Uint8Array(await image.parts["image/png"].arrayBuffer()),
    bytes,
  );
  const own = w.menu(["copyMessage"]);
  w.choose("Copy Message");
  assert.deepEqual(await own, { action: "copyMessage" });
  const stale = w.menu(["copyImage"], file);
  w.choose("Copy Image");
  w.event.sender.emit("did-start-navigation", {
    isMainFrame: true,
    isSameDocument: false,
  });
  assert.equal(await w.deliver((await stale).ticket, bytes), false);
  const canceled = w.menu(["copyReply"]);
  w.menus.at(-1).options.callback();
  assert.equal(await canceled, undefined);
  assert.equal(w.writes.length, 1);
});

test("Finder is offered only after a successful matching download; executable files never get an open command", async () => {
  const w = chatWindow();
  const file = { key: "attachment-1", name: "../test.command" };
  const actions = ["saveFile", "openFile", "reveal"];
  const save = async (url) => {
    const menu = w.menu(actions, file);
    assert.deepEqual(
      w.menus.at(-1).items.map((i) => i.label),
      ["Save As…"],
    );
    w.choose("Save As…");
    return w.deliver((await menu).ticket, url);
  };
  assert.equal(await save("file:///tmp/other"), false);
  assert.equal(await save(deviceLink), false);
  const url = "https://files.example.org/content";
  for (const state of ["cancelled", "completed"]) {
    assert.equal(await save(url), true);
    const item = Object.assign(new EventEmitter(), {
      getURLChain: () => [url],
      getSavePath: () => __filename,
      setSaveDialogOptions: (options) => {
        assert.equal(options.defaultPath, "/downloads/test.command");
      },
    });
    w.event.sender.session.emit("will-download", {}, item, {});
    assert.equal(item.listenerCount("done"), 0);
    w.event.sender.session.emit("will-download", {}, item, w.event.sender);
    item.emit("done", {}, state);
  }
  assert.deepEqual(w.downloads, [url, url]);
  const menu = w.menu(actions, file);
  w.choose("Show in Finder");
  await menu;
  assert.deepEqual(w.reveals, [__filename]);
});

test("approval popup only accepts canonical action URLs, bounds stay within workArea, and IPC requests validate UUIDs", () => {
  const validActionId = "f0000000-0000-4000-a000-000000000901";
  const validThreadId = "f0000000-0000-4000-a000-000000000902";

  assert.equal(
    isApprovalActionURL(`${origin}/actions/${validActionId}`, origin),
    true,
  );
  assert.equal(
    isApprovalActionURL(
      `${origin}/actions/${validActionId}?desktopPopup=1`,
      origin,
    ),
    false,
  );
  assert.equal(
    isApprovalActionURL(`${origin}/actions/${validActionId}#frag`, origin),
    false,
  );
  assert.equal(
    isApprovalActionURL(`${origin}/actions/not-a-uuid`, origin),
    false,
  );
  assert.equal(
    isApprovalActionURL(`https://evil.example/actions/${validActionId}`, origin),
    false,
  );
  assert.equal(
    isApprovalActionURL(`${origin}/chats/${validActionId}`, origin),
    false,
  );

  assert.deepEqual(
    approvalPopupBounds({ x: 0, y: 25, width: 1440, height: 875 }),
    { x: 1004, y: 41, width: 420, height: 340 },
  );
  assert.deepEqual(
    approvalPopupBounds({ x: 100, y: 0, width: 380, height: 280 }),
    { x: 116, y: 16, width: 348, height: 248 },
  );

  assert.deepEqual(approvalRequest("settled", validActionId.toUpperCase()), {
    action: "settled",
    actionId: validActionId,
  });
  assert.deepEqual(approvalRequest("openThread", validThreadId), {
    action: "openThread",
    threadId: validThreadId,
  });
  assert.equal(approvalRequest("settled", "not-a-uuid"), null);
  assert.equal(approvalRequest("openThread", "../etc/passwd"), null);
  assert.equal(approvalRequest("other", validActionId), null);
});
