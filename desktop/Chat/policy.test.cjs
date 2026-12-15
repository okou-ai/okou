const assert = require("node:assert/strict");
const { test } = require("node:test");
const { trustedFrame, canRefresh } = require("./policy.cjs");

test("only the configured origin's top frame can request native operations", () => {
  const origin = "https://app.okou.ai";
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
test("refresh only after ten minutes hidden and safe, including the final visibility check", () => {
  const state = {
    now: 600000,
    hiddenSince: 0,
    visible: false,
    safe: true,
    locked: false,
  };
  assert.equal(canRefresh(state), true);
  assert.equal(canRefresh({ ...state, now: 599999 }), false);
  assert.equal(canRefresh({ ...state, visible: true }), false);
  assert.equal(canRefresh({ ...state, safe: false, locked: true }), false);
  assert.equal(canRefresh({ ...state, now: 1, locked: true }), true);
});
