"use strict";
const assert = require("node:assert/strict");
const { test } = require("node:test");
const {
  computerRequest,
  trustedFrame,
  permissionRequestHandler,
  previewAPI,
  canNavigate,
  commandWAction,
  acceptsIdentity,
  isNewVersion,
  canRefresh,
} = require("./policy.cjs");

const origin = "https://app.okou.ai";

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
test("Command-W returns to home before a separate press closes chat", () => {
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
  assert.equal(commandWAction(input, clerk, origin), null);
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

test("computer requests accept panel names or a single typed viewer target", () => {
  const id = "95460738-d1e0-443c-935b-47bdeedb4926";
  for (const action of ["desktop", "terminal"]) {
    assert.deepEqual(computerRequest(action, id), { action, connectionId: id });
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
    "online",
    "offline",
  ]) {
    assert.deepEqual(computerRequest(action), { action });
    assert.equal(computerRequest(action, id), null);
  }
  for (const action of ["show\nfailed", "signOut", "exec", {}, ["chrome"]]) {
    assert.equal(computerRequest(action), null);
  }
});
