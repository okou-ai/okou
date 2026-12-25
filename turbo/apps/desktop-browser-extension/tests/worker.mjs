// Exercise the installed worker entry point with a deterministic Chrome host.
// Run with Node 24+ using pnpm test.
import assert from "node:assert/strict";
import { createHash, createPublicKey, randomUUID } from "node:crypto";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { runInNewContext } from "node:vm";
import { webOrigin } from "../src/common.js";
import { controller } from "../src/driver.js";

function event() {
  const listeners = new Set();
  return {
    addListener(listener) {
      listeners.add(listener);
    },
    emit(...args) {
      return Promise.all(
        Array.from(listeners, (listener) => listener(...args)),
      );
    },
  };
}

test("the installed package declares the exact browser task permissions", async () => {
  const manifest = JSON.parse(
    await readFile(new URL("../manifest.json", import.meta.url)),
  );
  assert.equal(manifest.manifest_version, 3);
  assert.deepEqual(manifest.permissions.slice().sort(), [
    "alarms",
    "bookmarks",
    "debugger",
    "declarativeNetRequestWithHostAccess",
    "downloads",
    "favicon",
    "history",
    "nativeMessaging",
    "notifications",
    "offscreen",
    "scripting",
    "sessions",
    "sidePanel",
    "storage",
    "tabGroups",
    "tabs",
    "topSites",
    "webNavigation",
  ]);
  assert.deepEqual(manifest.host_permissions, ["<all_urls>"]);
  assert.deepEqual(manifest.optional_permissions, ["downloads.open"]);
  assert.equal(manifest.content_scripts, undefined);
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
    runtime: { id: "okou" },
    debugger: {
      async sendCommand(target, method, params) {
        assert.deepEqual(target, { tabId: 8 });
        calls.push({ method, params });
        if (method === "Accessibility.getFullAXTree") {
          return {
            nodes: [
              {
                nodeId: "10",
                frameId: "top",
                backendDOMNodeId: 12,
                role: { value: "textbox" },
                name: { value: "City" },
                value: { value: "sensitive input" },
                properties: [
                  { name: "url", value: "https://example.org/hidden" },
                ],
              },
              {
                nodeId: "11",
                role: { value: "checkbox" },
                properties: [
                  {
                    name: "checked",
                    value: {
                      type: "tristate",
                      value: "mixed",
                      sources: [{ text: "private source" }],
                    },
                  },
                  { name: "description", value: { value: "private text" } },
                  { name: "disabled", value: { value: "private value" } },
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
  assert.deepEqual(ax.nodes[1].properties, [
    { name: "checked", value: { type: "tristate", value: "mixed" } },
  ]);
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

  await driver.execute("Accessibility.getFullAXTree");
  const context = (id, origin, frameId) =>
    driver.observe("Runtime.executionContextCreated", {
      context: { id, origin, auxData: { type: "isolated", frameId } },
    });
  const resolve = () =>
    driver.execute("DOM.resolveNode", {
      backendNodeId: 12,
      executionContextId: 42,
    });
  context(1, "chrome-extension://other", "top");
  context(2, "chrome-extension://okou", "child");
  await resolve();
  assert.deepEqual(calls.at(-1).params, { backendNodeId: 12 });
  context(3, "chrome-extension://okou", "top");
  await resolve();
  assert.deepEqual(calls.at(-1).params, {
    backendNodeId: 12,
    executionContextId: 3,
  });
  driver.observe("Runtime.executionContextDestroyed", {
    executionContextId: 3,
  });
  await resolve();
  assert.deepEqual(calls.at(-1).params, { backendNodeId: 12 });
});

test("a shared edit stays on its resolved node and is consumed even if the user starts typing", async (t) => {
  const points = [];
  const writes = [];
  let inUse = false;
  class Input extends EventTarget {
    type = "text";
    isConnected = true;
    ownerDocument = { elementFromPoint: () => this };
    closest() {
      return null;
    }
    matches(selector) {
      if (selector.startsWith(":focus")) return inUse;
      return selector.startsWith("input,");
    }
    getBoundingClientRect() {
      return { x: 20, y: 30, width: 80, height: 20 };
    }
    get value() {
      return writes.at(-1) ?? "";
    }
    set value(text) {
      writes.push(text);
    }
    cloneNode() {
      return { value: this.value };
    }
    click() {
      this.dispatchEvent(new Event("click"));
    }
  }
  const field = new Input();
  const commits = [];
  field.addEventListener("change", () => commits.push(field.value));
  let clicks = 0;
  field.addEventListener("click", () => clicks++);
  globalThis.chrome = {
    tabs: { get: async () => ({ active: true }) },
    debugger: {
      async sendCommand(_target, method, params) {
        if (method === "Accessibility.getFullAXTree")
          return { nodes: [{ backendDOMNodeId: 5 }] };
        if (method === "DOM.resolveNode")
          return { object: { objectId: "field" } };
        assert.equal(method, "Runtime.callFunctionOn");
        assert.equal(params.objectId, "field");
        // Exercise the extension's actual serialized functions against a DOM
        // fixture. Only the local driver supplies declarations to the debugger.
        const fn = runInNewContext("(" + params.functionDeclaration + ")", {
          HTMLInputElement: Input,
          InputEvent: Event,
          Event,
        });
        const value = fn.apply(
          field,
          params.arguments.map((a) => a.value),
        );
        return { result: { value: structuredClone(value) } };
      },
    },
  };
  t.after(() => {
    delete globalThis.chrome;
  });
  const { execute } = controller(
    8,
    () => true,
    (point) => points.push(point),
  );
  await execute("Accessibility.getFullAXTree");
  const { object } = await execute("DOM.resolveNode", { backendNodeId: 5 });
  const call = (functionDeclaration) =>
    execute("Runtime.callFunctionOn", {
      objectId: object.objectId,
      functionDeclaration,
    });
  const focus = () => call("function() { this.focus(); }");
  const insert = (text) => execute("Input.insertText", { text });
  async function select() {
    await focus();
    await call("function() { this.select && this.select(); this.value = ''; }");
  }
  async function click() {
    await execute("Runtime.callFunctionOn", {
      objectId: object.objectId,
      functionDeclaration:
        "function(x, y) { let topDoc = this.ownerDocument; }",
      arguments: [{ value: 60 }, { value: 40 }],
    });
    for (const type of ["mousePressed", "mouseReleased"])
      await execute("Input.dispatchMouseEvent", {
        x: 60,
        y: 40,
        type,
        button: "left",
        clickCount: 1,
      });
  }
  await click();
  assert.equal(clicks, 1);
  assert.deepEqual(points.at(-1), { kind: "click", x: 60, y: 40 });
  await select();
  assert.deepEqual(writes, []);
  inUse = true;
  await assert.rejects(execute("Input.insertText", { text: "overwrite" }));
  assert.deepEqual(points.at(-1), { kind: "skip" });
  await assert.rejects(click());
  assert.equal(clicks, 1);
  inUse = false;
  await assert.rejects(execute("Input.insertText", { text: "unbound" }));
  await select();
  assert.deepEqual(await execute("Input.insertText", { text: "new" }), {});
  assert.deepEqual(writes, ["new"]);
  assert.deepEqual(points.at(-1), {
    kind: "type",
    x: 60,
    y: 40,
    rect: { x: 20, y: 30, width: 80, height: 20 },
  });
  await assert.rejects(insert("x"));
  await focus();
  for (const char of "你好🧪") await insert(char);
  assert.deepEqual(writes, ["new", "new你", "new你好", "new你好🧪"]);
  assert.deepEqual(commits, ["new"]);
  inUse = true;
  await assert.rejects(insert("x"));
  inUse = false;
  await assert.rejects(insert("x"));
  await focus();
  await insert("!");
  await execute("Runtime.evaluate", { expression: "1" });
  await assert.rejects(insert("x"));
  await focus();
  await insert("?");
  field.isConnected = false;
  await assert.rejects(insert("x"));
  assert.equal(field.value, "new你好🧪!?");
});

async function chromeId(variant) {
  const pem = await readFile(
    new URL(`../keys/chrome-${variant}.pub`, import.meta.url),
  );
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

async function verifyTabOrganization(action) {
  const tabs = [7, 7, 7, 2].map((windowId, index) => ({
    id: 100 + index,
    url: "https://example.org/" + index,
    windowId,
    index,
    pinned: false,
    groupId: -1,
  }));
  const groups = new Map();
  const find = (id) => tabs.find((tab) => tab.id === id);
  chrome.tabs.get = async (id) => ({ ...find(id) });
  chrome.tabs.query = async ({ groupId }) =>
    tabs.filter((tab) => groupId === undefined || tab.groupId === groupId);
  chrome.tabs.update = async (id, options) => Object.assign(find(id), options);
  chrome.tabGroups.get = async (id) => ({ ...groups.get(id) });
  chrome.tabs.group = async ({ tabIds, groupId, createProperties }) => {
    if (groupId !== undefined && createProperties)
      throw Error("Cannot specify a window for an existing group");
    const id = groupId ?? groups.size + 1;
    const windowId =
      groups.get(id)?.windowId ?? createProperties?.windowId ?? 2;
    groups.set(id, { id, windowId });
    for (const tabId of tabIds)
      Object.assign(find(tabId), { groupId: id, windowId, pinned: false });
    return id;
  };

  const { items } = (await action("tabs.search", { query: "example" })).result;
  const [first, second, third, other] = items.map((tab) => tab.id);
  const preview = (args) =>
    action("changes.preview", { op: "tabs.group", args });
  const apply = (plan) => action("changes.apply", { preview: plan.preview });
  const pair = { tabs: [first, second] };
  const plan = (await preview(pair)).result;
  assert.match(plan.detail, /New group.*window 7/);
  assert.match((await preview({ tabs: [first, other] })).error, /window/);

  await action("tabs.update", { tabs: [first], pinned: true });
  assert.equal((await action("tabs.get", { tab: first })).result.pinned, true);
  assert.match((await apply(plan)).error, /pinned/);
  assert.match((await action("tabs.group", pair)).error, /pinned/);
  assert.equal(tabs[0].pinned, true);
  assert.equal(tabs[1].groupId, -1);

  await action("tabs.update", { tabs: [first], pinned: false });
  const stale = (await preview(pair)).result;
  tabs[0].windowId = tabs[1].windowId = 2;
  assert.match((await apply(stale)).error, /expired/);
  assert.equal(tabs[0].groupId, -1);
  tabs[0].windowId = tabs[1].windowId = 7;

  const created = (await apply((await preview(pair)).result)).result;
  assert.deepEqual(created.members, pair.tabs);
  assert.equal(tabs[0].windowId, 7);
  const group = created.group.id;
  assert.match((await preview({ tabs: [other], group })).error, /window/);
  const add = { tabs: [third], group };
  // The user pins the tab while Chrome is resolving the target group.
  const getGroup = chrome.tabGroups.get;
  chrome.tabGroups.get = async (id) => {
    tabs[2].pinned = true;
    return getGroup(id);
  };
  assert.match((await action("tabs.group", add)).error, /pinned/);
  assert.equal(tabs[2].pinned, true);
  chrome.tabGroups.get = getGroup;
  await action("tabs.update", { tabs: [third], pinned: false });
  const joined = await action("tabs.group", add);
  assert.deepEqual(joined.result.members, [first, second, third]);
  assert.equal(tabs[2].windowId, 7);

  // The user can move an entire group before Chrome returns the result.
  const groupTabs = chrome.tabs.group;
  chrome.tabs.group = async (options) => {
    const id = await groupTabs(options);
    groups.get(id).windowId = tabs[3].windowId = 7;
    return id;
  };
  assert.match(
    (await action("tabs.group", { tabs: [other] })).error,
    /Inspect/,
  );
}

async function verifyTabGroups(send, t) {
  const tabs = new Map();
  const groups = new Map();
  chrome.windows.getAll = async () => [{ id: 2 }];
  chrome.tabs.create = async (options) => {
    const tab = { id: 10 + tabs.size, status: "complete", ...options };
    tabs.set(tab.id, tab);
    return tab;
  };
  chrome.tabs.get = async (id) => tabs.get(id);
  chrome.tabs.group = async ({
    tabIds,
    groupId = groups.size + 1,
    createProperties,
  }) => {
    const windowId =
      groups.get(groupId)?.windowId ?? createProperties?.windowId ?? 2;
    if (!groups.has(groupId)) groups.set(groupId, { windowId });
    for (const id of tabIds) Object.assign(tabs.get(id), { windowId, groupId });
    return groupId;
  };
  chrome.tabGroups.get = async (id) => groups.get(id);
  chrome.tabGroups.update = async (id, options) =>
    Object.assign(groups.get(id), options);
  chrome.debugger.attach = async ({ tabId }) => assert.ok(tabs.has(tabId));
  chrome.debugger.sendCommand = async ({ tabId }) => assert.ok(tabs.has(tabId));

  async function open(group, title) {
    const binding = randomUUID();
    const result = await send("bind", binding, { group, title });
    assert.equal(result.background, true);
    await send("release", binding);
    return [...tabs.values()].at(-1).groupId;
  }

  const chat = randomUUID();
  const id = await open(chat, "  机票\u202e比价  ");
  assert.equal(groups.get(id).title, "Okou · 机票比价");
  assert.equal(await open(chat, "Hotels"), id);
  assert.equal(groups.get(id).title, "Okou · 机票比价");
  groups.get(id).title = "My trip";
  assert.equal(await open(chat, "Train tickets"), id);
  assert.equal(groups.get(id).title, "My trip");
  const other = await open(randomUUID(), "机票比价");
  assert.notEqual(other, id);
  assert.equal(groups.get(other).title, "Okou · 机票比价");
  assert.equal(groups.get(await open(randomUUID())).title, "Okou");
  assert.equal(groups.get(await open(randomUUID(), "   ")).title, "Okou");

  await t.test(
    "link results follow the held window and expire on navigation",
    async () => {
      const run = randomUUID();
      const source = {
        id: 90,
        url: "https://example.org/start",
        windowId: 7,
        active: false,
      };
      tabs.set(source.id, source);
      chrome.tabs.query = async () => [...tabs.values()];
      const tab = (await send("tabs")).tabs[0].id;
      await send("bind", "source", { tab, run, group: chat });
      const args = { tab, selector: "a" };
      const op = "element.openBackground";
      const request = () =>
        send("action", randomUUID(), { run, group: chat, op, args });
      const status = async () =>
        (
          await send("action", randomUUID(), {
            run,
            group: chat,
            op: "task.status",
            args: {},
          })
        ).result;
      const url = "https://example.org/result?private=1";
      let failed = false;
      chrome.webNavigation.getFrame = async ({ tabId }) => ({
        documentId: "page-" + tabId,
        url: tabs.get(tabId).url,
        errorOccurred: tabId !== source.id && failed,
      });
      chrome.scripting.executeScript = async ({ target }) => [
        {
          documentId: target.documentIds[0],
          result: { backgroundUrl: url },
        },
      ];
      const before = tabs.size;
      assert.ok(
        (await send("action", randomUUID(), { run: randomUUID(), op, args }))
          .error,
      );
      assert.ok(
        (
          await send("action", randomUUID(), {
            run,
            op,
            args: { ...args, url },
          })
        ).error,
      );
      assert.equal(tabs.size, before);
      const { result } = await request();
      assert.deepEqual(result, {
        opened: true,
        ready: true,
        tab: result.tab,
        origin: "https://example.org",
      });
      const child = [...tabs.values()].at(-1);
      assert.equal(child.url, url);
      assert.equal(child.windowId, 7);
      assert.equal(child.active, false);
      assert.notEqual(child.groupId, id);
      assert.equal(groups.get(child.groupId).title, "Okou");
      assert.deepEqual((await status()).opened, [
        { source: tab, tab: result.tab },
      ]);
      assert.equal(
        (await send("bind", "child", { run, tab: result.tab })).background,
        true,
      );
      await send("release", "child");
      chrome.tabs.onUpdated.emit(child.id, { status: "loading" });
      assert.deepEqual((await status()).opened, []);
      failed = true;
      const unconfirmed = await request();
      assert.equal(unconfirmed.result.ready, false);
      assert.equal(unconfirmed.result.tab, null);
      assert.equal(tabs.size, before + 2);
      // A source can navigate while Chrome commits its child. Relisting the
      // tabs must not associate that child with a new document.
      const getFrame = chrome.webNavigation.getFrame;
      failed = false;
      chrome.webNavigation.getFrame = async (target) => {
        if (target.tabId !== source.id)
          chrome.tabs.onUpdated.emit(source.id, { status: "loading" });
        return getFrame(target);
      };
      assert.ok((await request()).error);
      args.tab = (await send("tabs")).tabs.find((item) => item.busy).id;
      assert.deepEqual((await status()).opened, []);
      assert.equal(tabs.size, before + 3);
      chrome.scripting.executeScript = async () => {
        chrome.tabs.onUpdated.emit(source.id, { status: "loading" });
        return [{ documentId: "page-90", result: { backgroundUrl: url } }];
      };
      assert.ok((await request()).error);
      assert.equal(tabs.size, before + 3);
      await send("release", "source");
    },
  );
}

async function verifySnapshotTransfer(send, tree) {
  const snapshot = (params) =>
    send("cdp", "a", { method: "Accessibility.getFullAXTree", params });
  const read = (snapshotId, offset) =>
    send("cdp", "a", {
      method: "Okou.readSnapshotChunk",
      params: { snapshotId, offset },
    });
  const optIn = { okouSnapshotChunks: true };
  const size = (value) => Buffer.byteLength(JSON.stringify(value));
  const node = { name: { value: "网球".repeat(200) } };
  const tail = { name: { value: "" } };
  const expected = { nodes: [tail] };
  // Fill the entire native message, including its request UUID, to the byte.
  const space =
    1000000 - size({ id: randomUUID(), body: { result: expected } });
  const rowSize = size(node) + 1;
  tail.name.value = "x".repeat(space % rowSize);
  expected.nodes.push(...Array(Math.floor(space / rowSize)).fill(node));
  tree.nodes = expected.nodes.map((item) => ({
    ...item,
    value: { value: "private" },
  }));
  assert.deepEqual(JSON.parse(JSON.stringify(await snapshot(optIn))), {
    result: expected,
  });
  tail.name.value += "x";
  assert.equal(
    (await snapshot({})).error,
    "Response exceeds the Chrome message limit",
  );

  const first = await snapshot(optIn);
  assert.equal(first.offset, 0);
  assert.equal(first.total, size(expected));
  assert.equal(first.done, false);
  assert.equal((await read(first.snapshotId, 1)).error, "SNAPSHOT_INVALID");
  const blocks = [];
  let part = first;
  let received = 0;
  for (;;) {
    assert.equal(part.snapshotId, first.snapshotId);
    assert.equal(part.offset, received);
    assert.ok(size({ id: randomUUID(), body: part }) <= 1000000);
    const block = Buffer.from(part.chunk, "base64");
    blocks.push(block);
    received += block.length;
    if (part.done) break;
    assert.equal(block.length, 384 * 1024);
    part = await read(first.snapshotId, received);
  }
  assert.deepEqual(JSON.parse(Buffer.concat(blocks).toString()), expected);
  assert.equal(
    (await read(first.snapshotId, received)).error,
    "SNAPSHOT_EXPIRED",
  );

  const stale = await snapshot(optIn);
  chrome.tabs.onUpdated.emit(1, { status: "loading" });
  assert.equal(
    (await read(stale.snapshotId, 384 * 1024)).error,
    "SNAPSHOT_EXPIRED",
  );
  tree.nodes = Array(14000).fill(node);
  assert.equal((await snapshot(optIn)).error, "SNAPSHOT_TOO_LARGE");
}

for (const [variant, host] of [
  ["production", "ai.okou.chrome"],
  ["store", "ai.okou.chrome"],
  ["development", "ai.okou.chrome.dev"],
]) {
  const title = `the ${variant} worker connects to ${host} and keeps shared tabs until explicitly stopped`;
  test(title, { timeout: 5000 }, async (t) => {
    const tabs = [
      {
        id: 1,
        url: "https://example.org/edit?draft=1",
        active: true,
        windowId: 2,
      },
      { id: 2, url: "https://example.org/", incognito: true },
      { id: 3, url: "chrome://extensions" },
    ];
    const detached = [];
    const activity = [];
    let documentId = "document";
    let hidden = false;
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
    const send = async (kind, binding, body = {}) => {
      const id = randomUUID();
      const p = Promise.withResolvers();
      pending.set(id, p.resolve);
      await port.onMessage.emit({ id, kind, binding, ...body });
      return p.promise;
    };
    const tree = { nodes: [] };
    const largeImage = Buffer.alloc(1100000, 23);
    const rules = [];
    let siteAccess = true;
    let navigationError = false;
    let historyCalls = 0;
    let uploadCalls = 0;
    const replies = [];
    const bookmark = { title: "Design", id: "4", url: tabs[0].url };
    const asset = {
      url: "https://example.org/report",
      name: "Report",
      tag: "a",
    };
    const fromStore = variant === "store";
    const id = fromStore
      ? "bmognlenmkabmphpncckgpgihdapkief"
      : await chromeId(variant);
    const saved = {
      id: 10,
      url: asset.url,
      filename: "/Downloads/report.txt",
      state: "complete",
      exists: true,
      fileSize: 5,
      byExtensionId: id,
    };
    const manifest = {
      version: "0.2.9",
      ...(fromStore ? {} : { key: variant }),
      manifest_version: 3,
      permissions: ["tabs"],
      background: { service_worker: "worker.js" },
    };
    let disk = { ...manifest, version: "0.2.10" };
    let install = {
      enabled: true,
      installType: fromStore ? "normal" : "development",
    };
    let reloads = 0;
    const tick = () => chrome.alarms.onAlarm.emit({ name: "cleanup" });
    globalThis.chrome = {
      runtime: {
        id,
        onConnect: event(),
        onStartup: event(),
        onInstalled: event(),
        onMessage: event(),
        getManifest: () => manifest,
        getURL: (file) =>
          file === "manifest.json"
            ? "data:application/json," +
              encodeURIComponent(JSON.stringify(disk))
            : "chrome-extension://test/" + file,
        reload() {
          reloads++;
        },
        connectNative(name) {
          assert.equal(name, host);
          return port;
        },
      },
      extension: { inIncognitoContext: false },
      management: { getSelf: async () => install },
      permissions: {
        getAll: async () => ({ permissions: ["tabs"] }),
        contains: async () => siteAccess,
      },
      declarativeNetRequest: {
        getSessionRules: async () => [],
        updateSessionRules: async (options) => rules.push(options),
      },
      webNavigation: {
        onCommitted: event(),
        getFrame: async () => ({
          url: tabs[0].url,
          documentId,
          errorOccurred: navigationError,
        }),
      },
      scripting: {
        async executeScript({ target, world, func, args }) {
          assert.deepEqual(target, { tabId: 1, documentIds: [documentId] });
          assert.equal(world, "ISOLATED");
          let result;
          if (func.name === "installActivity") {
            const channel = {
              name: args[0],
              sender: { tab: tabs[0], documentId, frameId: 0 },
              onDisconnect: event(),
              onMessage: event(),
              messages: [],
              postMessage(point) {
                this.messages.push(point);
              },
              disconnect() {
                this.closed = true;
              },
            };
            activity.push(channel);
            chrome.runtime.onConnect.emit(channel);
          }
          if (func.name === "setCaptureMode") hidden = args[0];
          if (func.name === "documentAction")
            result = { text: "A design document" };
          if (func.name === "resources") result = [asset];
          if (func.name === "readResource")
            result = { data: btoa("notes"), type: "text/plain" };
          if (func.name === "fileInputs" && !args.length)
            result = [{ label: "Attachment", index: 0 }];
          if (func.name === "fileInputs" && args.length) {
            assert.equal(atob(args[2]), "notes");
            uploadCalls++;
            result = { attached: true };
          }
          return [{ documentId, result }];
        },
      },
      topSites: { get: async () => [tabs[0]] },
      sessions: {
        getRecentlyClosed: async () => [{ tab: tabs[0] }, { tab: tabs[1] }],
      },
      bookmarks: {
        search: async () => [bookmark],
        get: async () => [bookmark],
        update: async (id, { title }) => {
          assert.equal(id, bookmark.id);
          bookmark.title = title;
          return bookmark;
        },
      },
      downloads: {
        download: async ({ url }) => {
          assert.equal(url, asset.url);
          return saved.id;
        },
        search: async ({ id }) => (id === saved.id ? [saved] : []),
      },
      history: {
        async search(options) {
          historyCalls++;
          assert.equal(options.text, "Design");
          return [
            { title: "Design", url: "https://example.org/?private" },
            { url: "chrome://settings" },
          ];
        },
      },
      storage: { local: { get: async () => ({}), set: async () => {} } },
      tabs: {
        query: async ({ active }) =>
          active ? tabs.filter((tab) => tab.active) : tabs,
        get: async (id) => tabs.find((tab) => tab.id === id),
        update: async (id, args) =>
          Object.assign(
            tabs.find((tab) => tab.id === id),
            args,
          ),
        onUpdated: event(),
        onActivated: event(),
        onRemoved: event(),
      },
      tabGroups: { onRemoved: event() },
      windows: { onFocusChanged: event() },
      alarms: { onAlarm: event(), create() {} },
      debugger: {
        onDetach: event(),
        onEvent: event(),
        async sendCommand({ tabId }, method, params) {
          assert.equal(tabId, 1);
          if (method === "Page.handleJavaScriptDialog") {
            replies.push(params);
            return {};
          }
          if (method === "Accessibility.getFullAXTree") return tree;
          if (method === "Page.captureScreenshot") {
            assert.equal(hidden, true);
            return { data: largeImage.toString("base64") };
          }
          assert.ok(["Page.enable", "Log.enable"].includes(method));
        },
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
    await import(`../src/worker.js?${variant}`);
    assert.equal((await ready.promise).protocol, 2);
    const fromPage = (page, message) =>
      new Promise((resolve) => {
        chrome.runtime.onMessage.emit(
          message,
          { id: chrome.runtime.id, url: chrome.runtime.getURL(page) },
          resolve,
        );
      });
    assert.equal((await fromPage("popup.html", "pick")).picked, true);
    await tick();
    assert.equal(reloads, 0, "keep a marked tab");
    tabs[0].active = false;
    const result = await send("tabs");
    assert.equal(result.tabs.length, 1);
    const tab = result.tabs[0].id;
    assert.equal(result.tabs[0].origin, "https://example.org");
    assert.equal(result.tabs[0].picked, true);
    assert.equal((await send("bind", "a", { tab })).background, true);
    await tick();
    assert.equal(reloads, 0, "keep a bound tab even without a task id");
    assert.equal((await send("tabs")).tabs[0].picked, false);
    assert.ok((await send("bind", "b", { tab })).error);
    assert.deepEqual(detached, []);
    await t.test(
      "oversized snapshots keep their tab and document binding",
      () => verifySnapshotTransfer(send, tree),
    );
    tabs[0].active = true;
    chrome.tabs.onActivated.emit({ tabId: 1 });
    chrome.windows.onFocusChanged.emit(2);
    assert.equal((await send("tabs")).tabs[0].busy, true);
    assert.deepEqual(detached, []);
    assert.deepEqual(activity[0].messages[0], { kind: "read" });
    tabs[0].pendingUrl = "https://example.org/next";
    assert.deepEqual(
      await send("cdp", "a", { method: "Accessibility.getFullAXTree" }),
      { error: "NAVIGATION_PENDING" },
    );
    delete tabs[0].pendingUrl;
    documentId = "next";
    chrome.webNavigation.onCommitted.emit({
      tabId: 1,
      frameId: 0,
      url: tabs[0].url,
      documentId,
    });
    assert.equal(activity[0].closed, true);
    tree.nodes = [];
    assert.deepEqual(
      await send("cdp", "a", { method: "Accessibility.getFullAXTree" }),
      { result: { nodes: [] } },
    );
    assert.deepEqual(activity[1].messages, [{ kind: "read" }]);
    await send("release", "a");
    assert.equal(activity[1].closed, true);
    tabs[0].active = false;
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
    assert.equal(activity.at(-1).closed, true);
    assert.equal(
      (await send("cdp", "c", { method: "Runtime.enable" })).closed,
      true,
    );
    assert.deepEqual(detached, [1]);
    const run = randomUUID();
    const action = (op, args = {}, binding = randomUUID(), owner = run) =>
      send("action", binding, { op, args, run: owner });
    const panel = (message) => fromPage("panel.html", message);
    const capabilities = (await action("capabilities.get")).result;
    assert.equal(capabilities.protocol, 2);
    assert.deepEqual(capabilities.reviewInPanel, []);
    for (const [category, names] of Object.entries({
      bookmarks: [
        "create",
        "get",
        "getChildren",
        "getSubTree",
        "getTree",
        "move",
        "remove",
        "search",
        "update",
      ],
      tabGroups: ["get", "move", "query", "update"],
      tabs: ["get", "group", "move", "query", "remove", "ungroup", "update"],
      windows: [
        "create",
        "get",
        "getAll",
        "getCurrent",
        "getLastFocused",
        "update",
      ],
    })) {
      for (const name of names)
        assert.equal(
          typeof capabilities.operations[category + "." + name],
          "string",
        );
    }
    assert.equal(capabilities.operations["tabs.readMany"], "tabs limit?");
    assert.equal(capabilities.operations["Runtime.evaluate"], undefined);
    assert.ok((await action("toString")).error);
    assert.ok((await action("tabs.search", { incognito: true })).error);
    assert.ok((await action("page.read", { tab: "invented" })).error);

    const search = { query: "Design" };
    chrome.runtime.onMessage.emit(
      { kind: "stopTask", run },
      { id: chrome.runtime.id, url: "https://example.org/" },
      () => assert.fail("Unauthorized UI message"),
    );
    assert.ok(
      (await action("history.search", { ...search, limit: 101 })).error,
    );
    assert.equal(historyCalls, 0);
    const history = await action("history.search", search, "query2");
    assert.equal((await panel("status")).active, 0);
    assert.equal(historyCalls, 1);
    assert.equal(history.result.items.length, 1);
    assert.equal(history.result.items[0].origin, "https://example.org");
    assert.ok(!JSON.stringify(history).includes("private"));
    const { ref } = history.result.items[0];
    assert.match(
      (await action("tabs.create", { ref }, "other", randomUUID())).error,
      /expired/,
    );
    assert.ok((await send("continue", "query2")).error);
    assert.equal(historyCalls, 1);
    for (const op of ["sessions.recent", "topSites.list"]) {
      const { result } = await action(op);
      assert.equal(result.items.length, 1);
      assert.equal(result.items[0].origin, "https://example.org");
    }
    const found = await action("bookmarks.search", search);
    const update = { id: found.result.items[0].id, title: "Updated" };
    assert.ok(
      (await action("bookmarks.update", update, "other", randomUUID())).error,
    );
    assert.equal(bookmark.title, "Design");
    assert.equal(
      (await action("bookmarks.update", update)).result.items[0].title,
      "Updated",
    );
    assert.equal(bookmark.title, "Updated");
    assert.match(
      (await action("bookmarks.remove", { id: update.id })).error,
      /changed/,
    );
    await action("clipboard.write", { text: "task draft" });
    assert.deepEqual(
      (await action("clipboard.read", {}, "second", randomUUID())).result,
      { text: "" },
    );
    assert.equal((await action("clipboard.read")).result.text, "task draft");
    const batch = await action("tabs.readMany", { tabs: [fresh, "stale"] });
    assert.equal(batch.result.items[0].result.text, "A design document");
    assert.ok(batch.result.items[1].error);
    navigationError = true;
    assert.ok((await action("tabs.read", { tab: fresh })).error);
    navigationError = false;
    siteAccess = false;
    assert.match(
      (await action("tabs.read", { tab: fresh })).error,
      /Allow this website/,
    );
    siteAccess = true;
    const preview = await action("changes.preview", {
      op: "tabs.update",
      args: { tabs: [fresh], pinned: true },
    });
    assert.equal(tabs[0].pinned, undefined);
    const edited = await action("changes.apply", {
      preview: preview.result.preview,
    });
    assert.equal(edited.result.items.length, 1);
    assert.equal(tabs[0].pinned, true);
    assert.deepEqual(
      (await action("changes.list")).result.items.map((entry) => entry.op),
      ["bookmarks.update", "tabs.update"],
    );
    assert.ok(
      (await action("changes.apply", { preview: preview.result.preview }))
        .error,
    );
    const close = await action("changes.preview", {
      op: "tabs.remove",
      args: { tabs: [fresh] },
    });
    chrome.tabs.onUpdated.emit(1, { status: "loading" });
    assert.match(
      (await action("changes.apply", { preview: close.result.preview })).error,
      /expired/,
    );
    assert.match(
      (await action("tabs.remove", { tabs: [fresh] })).error,
      /expired/,
    );
    const live = (await send("tabs")).tabs[0].id;
    await send("bind", "held", { tab: live, run });
    assert.ok(
      (
        await action(
          "network.policy",
          { tab: live, block: ["image"] },
          "intruder",
          randomUUID(),
        )
      ).error,
    );
    assert.equal(rules.length, 0);
    assert.ok(
      (await action("network.policy", { tab: live, block: ["main_frame"] }))
        .error,
    );
    assert.deepEqual(
      (await action("network.policy", { tab: live, block: ["image"] })).result,
      { blocked: ["image"] },
    );
    assert.deepEqual(rules[0].addRules[0].condition, {
      tabIds: [1],
      resourceTypes: ["image"],
    });
    const screenshot = await action("page.screenshot", { tab: live }, "png");
    assert.equal(hidden, false);
    let part = screenshot;
    const bytes = [];
    while (true) {
      bytes.push(Buffer.from(part.chunk, "base64"));
      if (!part.next) break;
      assert.equal(part.next, "read");
      part = await send("continue", "png", {
        offset: part.offset + bytes.at(-1).length,
      });
    }
    assert.equal(part.result.size, largeImage.length);
    assert.deepEqual(Buffer.concat(bytes), largeImage);
    await action("page.screenshot", { tab: live }, "bad-offset");
    assert.ok((await send("continue", "bad-offset", { offset: 1 })).error);
    await t.test("responds only to a live dialog on the held tab", async () => {
      const args = { tab: live, accept: false };
      assert.ok((await action("dialog.respond", args)).error);
      chrome.debugger.onEvent.emit(
        { tabId: 1 },
        "Page.javascriptDialogOpening",
        {
          type: "confirm",
          url: tabs[0].url,
        },
      );
      assert.ok(
        (await action("dialog.respond", { ...args, accept: "false" })).error,
      );
      assert.deepEqual((await action("dialog.respond", args)).result, {
        dispatched: true,
      });
      chrome.debugger.onEvent.emit(
        { tabId: 1 },
        "Page.javascriptDialogClosed",
        {},
      );
      assert.ok((await action("dialog.respond", args)).error);
      assert.deepEqual(replies, [{ accept: false }]);
    });
    await t.test(
      "delivers assets and only this run's completed downloads without a panel",
      async () => {
        const listed = await action("assets.list", { tab: live });
        const ref = listed.result.items[0].asset;
        assert.equal(
          (await action("downloads.deliver", { asset: ref })).chunk,
          btoa("notes"),
        );
        const bundle = await action("assets.bundle", { assets: [ref] });
        assert.equal(
          JSON.parse(atob(bundle.chunk)).items[0].base64,
          btoa("notes"),
        );
        assert.ok((await action("media.save", { asset: ref })).result.download);
        const { download } = (await action("downloads.save", { asset: ref }))
          .result;
        const deliver = (id) => action("downloads.deliver", { download }, id);
        assert.ok(
          (
            await action(
              "downloads.deliver",
              { download },
              "other",
              randomUUID(),
            )
          ).error,
        );
        assert.ok(
          (await action("downloads.deliver", { download, asset: ref })).error,
        );
        assert.ok(
          (
            await action("downloads.deliver", {
              download,
              path: saved.filename,
            })
          ).error,
        );
        saved.exists = false;
        assert.ok((await deliver()).error);
        saved.exists = true;
        saved.state = "in_progress";
        assert.ok((await deliver()).error);
        saved.state = "complete";
        assert.deepEqual(await deliver("file"), {
          next: "download",
          download: { ref: download, path: saved.filename, size: 5 },
        });
        assert.deepEqual(
          (await send("continue", "file", { offset: 5 })).result,
          {
            size: 5,
            mime: "application/octet-stream",
          },
        );
        assert.equal((await deliver("moved")).next, "download");
        saved.filename = "/Downloads/other.txt";
        assert.match(
          (await send("continue", "moved", { offset: 5 })).error,
          /changed/,
        );
        assert.equal((await deliver("cancelled")).next, "download");
        await send("release", "cancelled");
        assert.ok((await send("continue", "cancelled", { offset: 5 })).error);
        asset.url = "https://other.example/file";
        const cross = (await action("assets.list", { tab: live })).result
          .items[0].asset;
        assert.match(
          (await action("downloads.deliver", { asset: cross })).error,
          /cross-site/,
        );
        assert.ok((await action("assets.bundle", { assets: [cross] })).error);
      },
    );
    const fields = await action("uploads.choose", { tab: live });
    const upload = {
      field: fields.result.items[0].field,
      file: { name: "notes.txt", size: 5 },
    };
    for (const file of [
      { name: "../notes", size: 5 },
      { name: "bad\\path", size: 5 },
      { name: "notes", size: 0 },
      { name: "notes", size: capabilities.limits.fileBytes + 1 },
    ]) {
      assert.ok((await action("uploads.attach", { ...upload, file })).error);
    }
    assert.ok(
      (await action("uploads.attach", upload, "wrong", randomUUID())).error,
    );
    assert.equal(uploadCalls, 0);
    assert.deepEqual(await action("uploads.attach", upload, "upload2"), {
      next: "write",
      offset: 0,
    });
    assert.deepEqual(
      await send("continue", "upload2", { chunk: btoa("no"), offset: 0 }),
      { next: "write", offset: 2 },
    );
    assert.equal(uploadCalls, 0);
    assert.equal(
      (await send("continue", "upload2", { chunk: btoa("tes"), offset: 2 }))
        .result.attached,
      true,
    );
    assert.equal(uploadCalls, 1);
    assert.equal(
      (await action("uploads.attach", upload, "lost")).next,
      "write",
    );
    await send("release", "lost");
    assert.ok(
      (await send("continue", "lost", { chunk: btoa("notes"), offset: 0 }))
        .error,
    );
    assert.equal(uploadCalls, 1);
    assert.equal(
      (await action("uploads.attach", upload, "shared")).next,
      "write",
    );
    tabs[0].active = true;
    chrome.tabs.onActivated.emit({ tabId: 1 });
    chrome.windows.onFocusChanged.emit(2);
    assert.deepEqual((await action("task.status")).result.held, [live]);
    assert.ok(
      (await send("bind", "intruder", { tab: live, run: randomUUID() })).error,
    );
    assert.equal(
      (await send("continue", "shared", { chunk: btoa("notes"), offset: 0 }))
        .result.attached,
      true,
    );
    assert.equal(uploadCalls, 2);
    assert.equal(
      (await action("uploads.attach", upload, "stopped")).next,
      "write",
    );
    assert.deepEqual((await action("tabs.release", { tab: live })).result, {
      released: true,
    });
    assert.equal(activity.at(-1).closed, true);
    assert.deepEqual(rules.at(-1), { removeRuleIds: [2] });
    assert.equal(
      (await send("bind", "new-owner", { tab: live, run })).background,
      false,
    );
    assert.ok(
      (await send("continue", "stopped", { chunk: btoa("notes"), offset: 0 }))
        .error,
    );
    assert.equal(uploadCalls, 2);
    assert.deepEqual((await action("task.finish")).result, { released: true });
    assert.equal(activity.at(-1).closed, true);
    assert.equal((await send("tabs")).tabs[0].busy, false);
    assert.equal(
      (await action("tabs.read", { tab: live })).result.text,
      "A design document",
    );
    await send("bind", "final", { tab: live, run });
    assert.equal(
      (await action("page.screenshot", { tab: live }, "cancel")).next,
      "read",
    );
    await panel({ kind: "stopTask", run });
    assert.ok((await send("continue", "cancel", { offset: 384 * 1024 })).error);
    assert.equal(
      (await panel("status")).tasks.some((task) => task.run === run),
      false,
    );
    await panel("stop");
    assert.deepEqual((await action("clipboard.read")).result, { text: "" });
    assert.equal(historyCalls, 1);
    await t.test(
      "new background groups use task names and preserve existing titles",
      (t) => verifyTabGroups(send, t),
    );
    await t.test("organize unpinned tabs within their own window", () =>
      verifyTabOrganization(action),
    );
    if (fromStore) {
      await t.test("leave Web Store updates to Chrome", async () => {
        await send("stop");
        await tick();
        assert.equal(reloads, 0);
      });
      return;
    }
    await t.test(
      "reload only a newer unpacked build between tasks",
      async () => {
        await send("stop");
        const upgrade = disk;
        for (const version of [
          "0.2.9",
          "0.2.8",
          "0.1.99",
          "0.2.010",
          "0.2.10-beta",
          "1.0.65536",
        ]) {
          disk = { ...manifest, version };
          await tick();
        }
        for (const change of [
          { key: "another extension" },
          { permissions: ["tabs", "downloads"] },
          { background: undefined },
          { minimum_chrome_version: "200" },
        ]) {
          disk = { ...upgrade, ...change };
          await tick();
        }
        disk = undefined;
        await tick();
        disk = upgrade;
        const development = install;
        install = { enabled: true, installType: "normal" };
        await tick();
        install = { ...development, enabled: false };
        await tick();
        assert.equal(reloads, 0);

        // A task can start while Chrome reads the local bundle.
        const reading = Promise.withResolvers();
        install = reading.promise;
        const checking = tick();
        await action("task.name", { name: "Keep this task" });
        reading.resolve(development);
        await checking;
        await tick();
        assert.equal(reloads, 0);
        assert.equal(
          (await action("task.status")).result.name,
          "Keep this task",
        );
        await action("task.finish");
        await Promise.all([tick(), tick()]);
        assert.equal(reloads, 1);
      },
    );
  });
}
