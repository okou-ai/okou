// Exercise the installed worker entry point with a deterministic Chrome host.
// Run with Node 24+ using node --test desktop/scripts/chrome_extension_test.mjs.
import assert from "node:assert/strict";
import { createHash, createPublicKey, randomUUID } from "node:crypto";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { controller, webOrigin } from "../ChromeExtension/driver.js";

function event() {
  const listeners = new Set();
  return {
    addListener(listener) {
      listeners.add(listener);
    },
    emit(...args) {
      for (const listener of listeners) listener(...args);
    },
  };
}

test("the manifest exposes only the extension UI and native bridge", async () => {
  const manifest = JSON.parse(
    await readFile(
      new URL("../ChromeExtension/manifest.json", import.meta.url),
    ),
  );
  assert.equal(manifest.manifest_version, 3);
  assert.deepEqual(manifest.permissions.slice().sort(), [
    "alarms",
    "debugger",
    "nativeMessaging",
    "storage",
    "tabGroups",
    "tabs",
  ]);
  assert.equal(manifest.host_permissions, undefined);
  assert.equal(manifest.externally_connectable, undefined);
  assert.equal(
    webOrigin("https://example.org/a?private=1#fragment"),
    "https://example.org",
  );
  for (const url of [
    "file:///tmp/test",
    "chrome://settings",
    "https://user@example.org",
    "data:,test",
  ]) {
    assert.equal(webOrigin(url), null);
  }
});

test("only snapshot elements on the selected tab can reach the debugger", async (t) => {
  const calls = [];
  globalThis.chrome = {
    debugger: {
      async sendCommand(target, method, params) {
        assert.deepEqual(target, { tabId: 8 });
        calls.push({ method, params });
        if (method === "Accessibility.getFullAXTree") {
          return {
            nodes: [
              {
                nodeId: "10",
                backendDOMNodeId: 12,
                role: { value: "textbox" },
                name: { value: "City" },
                value: { value: "sensitive input" },
                properties: [
                  { name: "url", value: "https://example.org/hidden" },
                ],
              },
            ],
          };
        }
        if (method === "DOM.resolveNode")
          return { object: { objectId: "selected", description: "private" } };
        throw new Error("Unexpected debugger request");
      },
    },
  };
  t.after(() => {
    delete globalThis.chrome;
  });
  const driver = controller(8, () => true);
  for (const [method, params] of [
    ["Storage.getCookies", {}],
    ["Network.getAllCookies", {}],
    ["Target.getTargets", {}],
    ["Page.navigate", { url: "chrome://settings" }],
    ["Page.captureScreenshot", {}],
    ["Runtime.evaluate", { expression: "window.location" }],
    ["Input.insertText", { text: "unbound" }],
    ["DOM.resolveNode", { backendNodeId: 12 }],
  ])
    await assert.rejects(driver.execute(method, params));
  assert.deepEqual(calls, []);
  const ax = await driver.execute("Accessibility.getFullAXTree");
  assert.equal(ax.nodes[0].name.value, "City");
  assert.equal(ax.nodes[0].value, undefined);
  assert.equal(ax.nodes[0].properties, undefined);
  await assert.rejects(
    driver.execute("DOM.resolveNode", { backendNodeId: 13 }),
  );
  const element = await driver.execute("DOM.resolveNode", {
    backendNodeId: 12,
    executionContextId: 42,
  });
  assert.equal(element.object.description, undefined);
  assert.deepEqual(calls[1].params, { backendNodeId: 12 });
  await assert.rejects(
    driver.execute("Runtime.callFunctionOn", {
      objectId: "selected",
      functionDeclaration: "function(){return this.value}",
    }),
  );
  driver.invalidate();
  await assert.rejects(
    driver.execute("DOM.resolveNode", { backendNodeId: 12 }),
  );
  await assert.rejects(
    driver.execute("Runtime.callFunctionOn", {
      objectId: "selected",
      functionDeclaration: "function() { return this.isConnected; }",
    }),
  );
  assert.equal(calls.length, 2);
});

async function chromeId(variant) {
  const pem = await readFile(new URL(`chrome-${variant}.pub`, import.meta.url));
  const publicKey = createPublicKey(pem).export({
    type: "spki",
    format: "der",
  });
  return createHash("sha256")
    .update(publicKey)
    .digest("hex")
    .slice(0, 32)
    .replace(/./g, (digit) => "abcdefghijklmnop"[parseInt(digit, 16)]);
}

for (const [variant, host] of [
  ["production", "ai.okou.chrome"],
  ["development", "ai.okou.chrome.dev"],
]) {
  const title = `the ${variant} worker connects to ${host} and releases tabs on takeover`;
  test(title, { timeout: 5000 }, async (t) => {
    const tabs = [
      {
        id: 1,
        url: "https://example.org/edit?draft=1",
        active: false,
        windowId: 2,
      },
      { id: 2, url: "https://example.org/", incognito: true },
      { id: 3, url: "chrome://extensions" },
    ];
    const detached = [];
    const pending = new Map();
    const ready = Promise.withResolvers();
    const port = {
      onDisconnect: event(),
      onMessage: event(),
      postMessage(m) {
        if (m.profileId) ready.resolve(m);
        if (m.id) pending.get(m.id)(m.body);
      },
    };
    const send = (kind, binding, body = {}) => {
      const id = randomUUID();
      const p = Promise.withResolvers();
      pending.set(id, p.resolve);
      port.onMessage.emit({ id, kind, binding, ...body });
      return p.promise;
    };
    globalThis.chrome = {
      runtime: {
        id: await chromeId(variant),
        onStartup: event(),
        onInstalled: event(),
        onMessage: event(),
        getManifest: () => ({ version: "1" }),
        connectNative(name) {
          assert.equal(name, host);
          return port;
        },
      },
      extension: { inIncognitoContext: false },
      storage: { local: { get: async () => ({}), set: async () => {} } },
      tabs: {
        query: async () => tabs,
        get: async (id) => tabs.find((tab) => tab.id === id),
        onUpdated: event(),
        onActivated: event(),
        onRemoved: event(),
      },
      tabGroups: { onRemoved: event() },
      windows: { onFocusChanged: event() },
      alarms: { onAlarm: event(), create() {} },
      debugger: {
        onDetach: event(),
        async attach({ tabId }) {
          assert.equal(tabId, 1);
        },
        async detach({ tabId }) {
          detached.push(tabId);
        },
      },
    };
    t.after(() => {
      delete globalThis.chrome;
    });
    await import(`../ChromeExtension/worker.js?${variant}`);
    assert.equal((await ready.promise).protocol, 1);
    const result = await send("tabs");
    assert.equal(result.tabs.length, 1);
    const tab = result.tabs[0].id;
    assert.equal(result.tabs[0].origin, "https://example.org");
    assert.equal((await send("bind", "a", { tab })).background, true);
    assert.ok((await send("bind", "b", { tab })).error);
    assert.deepEqual(detached, []);
    chrome.tabs.onActivated.emit({ tabId: 1 });
    assert.equal(
      (await send("cdp", "a", { method: "Runtime.enable" })).closed,
      true,
    );
    assert.deepEqual(detached, [1]);
    chrome.tabs.onUpdated.emit(1, { status: "loading" });
    assert.ok((await send("bind", "b", { tab })).error);
    const fresh = (await send("tabs")).tabs[0].id;
    assert.notEqual(fresh, tab);
    assert.equal(
      (await send("bind", "c", { tab: fresh })).origin,
      "https://example.org",
    );
    chrome.debugger.onDetach.emit({ tabId: 1 }, "canceled_by_user");
    assert.equal(
      (await send("cdp", "c", { method: "Runtime.enable" })).closed,
      true,
    );
    assert.deepEqual(detached, [1]);
  });
}
