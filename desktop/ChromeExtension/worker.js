import { controller, webOrigin } from "./driver.js";

const host =
  chrome.runtime.id === "hhgdkphkgelbkkpkmhipademihjdgfcd"
    ? "ai.okou.chrome.dev"
    : "ai.okou.chrome";
const bindings = new Map();
const owned = new Map();
const handles = new Map();
const groups = new Map();
let grouping = Promise.resolve();
async function groupTab(tab, thread, current) {
  if (!current()) return;
  const key = thread && tab.windowId + "/" + thread;
  const groupId = key && groups.get(key);
  if (groupId != null) {
    await chrome.tabs.group({ tabIds: [tab.id], groupId });
    return;
  }
  const created = await chrome.tabs.group({ tabIds: [tab.id] });
  if (key) groups.set(key, created);
  const title = thread ? "Okou · " + thread.slice(0, 6) : "Okou";
  await chrome.tabGroups.update(created, {
    title,
    color: "blue",
    collapsed: false,
  });
}
chrome.tabGroups.onRemoved.addListener(({ id }) => {
  for (const [key, saved] of groups) if (saved === id) groups.delete(key);
});
let picked;
let port;
let name = "";
let profileId;
let connecting = false;

function status() {
  port?.postMessage({ kind: "status", active: bindings.size, name });
}
function allowed(tab) {
  return (
    !tab.incognito && tab.id != null && webOrigin(tab.url) && !tab.pendingUrl
  );
}
function handle(tab) {
  const previous = handles.get(tab.id);
  if (previous && previous.url === tab.url) return previous.id;
  const id = crypto.randomUUID();
  handles.set(tab.id, { url: tab.url, id });
  return id;
}
async function tabs() {
  return (await chrome.tabs.query({ windowType: "normal" }))
    .filter(allowed)
    .map((tab) => {
      const id = handle(tab);
      return {
        id,
        origin: webOrigin(tab.url),
        active: tab.active,
        picked: picked === id,
        busy: owned.has(tab.id),
      };
    });
}
async function release(id, detach = true) {
  const b = bindings.get(id);
  if (!b) return;
  bindings.delete(id);
  b.driver?.invalidate();
  if (b.tabId != null && owned.get(b.tabId) === id) {
    try {
      if (detach && b.attached)
        await chrome.debugger.detach({ tabId: b.tabId });
    } catch {
      // Closing a tab or cancelling debugging can win the detach race.
    } finally {
      owned.delete(b.tabId);
    }
  }
  status();
}
async function stop() {
  await Promise.all([...bindings.keys()].map((id) => release(id)));
}
// tabs.create may resolve before the initial document has committed.
async function blankTab(id) {
  let tab = await chrome.tabs.get(id);
  const limit = Date.now() + 3000;
  while (
    !tab.active &&
    (!tab.url || tab.status === "loading") &&
    Date.now() < limit
  ) {
    await new Promise((resolve) => setTimeout(resolve, 30));
    tab = await chrome.tabs.get(id);
  }
  if (tab.active || tab.url !== "about:blank" || tab.pendingUrl)
    throw new Error("Tab changed");
  return tab;
}
async function bind({ binding: id, tab: reference, group }) {
  if (bindings.has(id)) throw new Error("Already bound");
  const b = {};
  bindings.set(id, b);
  const current = () => bindings.get(id) === b;
  try {
    let tab;
    if (reference) {
      const entry = [...handles].find(([, saved]) => saved.id === reference);
      if (!entry) throw new Error("Unknown tab");
      tab = await chrome.tabs.get(entry[0]);
      if (!allowed(tab) || handle(tab) !== reference)
        throw new Error("Tab has changed");
      if (picked === reference) picked = undefined;
    } else {
      const windows = await chrome.windows.getAll({ windowTypes: ["normal"] });
      const window = windows.find((w) => !w.incognito);
      if (!window || !current()) throw new Error("Open Chrome first");
      tab = await chrome.tabs.create({
        windowId: window.id,
        active: false,
        url: "about:blank",
      });
      tab = await blankTab(tab.id);
      if (current() && !tab.active) {
        const next = grouping.then(() => groupTab(tab, group, current));
        grouping = next.catch(() => {});
        await next;
      }
    }
    if (!current() || tab.id == null || owned.has(tab.id))
      throw new Error("Tab busy");
    b.tabId = tab.id;
    owned.set(tab.id, id);
    await chrome.debugger.attach({ tabId: tab.id }, "1.3");
    if (!current()) {
      await chrome.debugger.detach({ tabId: tab.id });
      throw new Error("Stopped");
    }
    b.attached = true;
    const actual = await chrome.tabs.get(tab.id);
    if (
      reference
        ? !allowed(actual) || handle(actual) !== reference
        : actual.active || actual.url !== "about:blank"
    )
      throw new Error("Tab changed");
    b.driver = controller(tab.id, current);
    status();
    return {
      origin: webOrigin(actual.url) ?? "about:blank",
      background: !actual.active,
    };
  } catch (e) {
    await release(id);
    throw e;
  }
}
async function request(m) {
  switch (m.kind) {
    case "tabs":
      return { tabs: await tabs() };
    case "bind":
      return bind(m);
    case "release":
      return release(m.binding);
    case "stop":
      return stop();
    case "rename":
      name = m.name;
      await chrome.storage.local.set({ name });
      status();
      return;
    case "cdp": {
      const b = bindings.get(m.binding);
      if (!b?.attached || !b.driver)
        return {
          closed: true,
          error: "Tab released. Check the target before continuing.",
        };
      const tab = await chrome.tabs.get(b.tabId);
      if (
        tab.incognito ||
        tab.pendingUrl ||
        (tab.url !== "about:blank" && !webOrigin(tab.url))
      ) {
        await release(m.binding);
        return { closed: true, error: "Unsupported page" };
      }
      return { result: await b.driver.execute(m.method, m.params) };
    }
  }
  throw new Error("Unknown command");
}
async function receive(source, m) {
  let body;
  try {
    body = await request(m);
  } catch {
    // Debugger errors can include private URLs or page content.
    body = {
      error:
        m.kind === "bind"
          ? "Tab unavailable, changed or already controlled"
          : "Action unavailable. Check the page before continuing.",
    };
  }
  if (source !== port || !m.id) return;
  const reply = { id: m.id, body };
  if (new TextEncoder().encode(JSON.stringify(reply)).length > 1000000)
    reply.body = { error: "Response exceeds the Chrome message limit" };
  source.postMessage(reply);
}
async function connect() {
  if (connecting || port || chrome.extension.inIncognitoContext) return;
  connecting = true;
  try {
    const saved = await chrome.storage.local.get(["profileId", "name"]);
    profileId = saved.profileId ?? crypto.randomUUID();
    name = saved.name ?? "";
    if (!saved.profileId) await chrome.storage.local.set({ profileId });
    const source = chrome.runtime.connectNative(host);
    port = source;
    source.onDisconnect.addListener(() => {
      void chrome.runtime.lastError;
      if (port !== source) return;
      port = undefined;
      handles.clear();
      picked = undefined;
      void stop();
      chrome.alarms.create("desktop", { delayInMinutes: 0.5 });
    });
    source.onMessage.addListener((message) => void receive(source, message));
    source.postMessage({
      profileId,
      name,
      protocol: 1,
      version: chrome.runtime.getManifest().version,
    });
  } finally {
    connecting = false;
  }
}
chrome.debugger.onDetach.addListener(
  ({ tabId }) => void release(owned.get(tabId), false),
);
chrome.tabs.onActivated.addListener(
  ({ tabId }) => void release(owned.get(tabId)),
);
chrome.windows.onFocusChanged.addListener(async (windowId) => {
  if (windowId === chrome.windows.WINDOW_ID_NONE || !owned.size) return;
  const [tab] = await chrome.tabs.query({ windowId, active: true });
  if (tab) await release(owned.get(tab.id));
});
chrome.tabs.onRemoved.addListener((tabId) => {
  handles.delete(tabId);
  void release(owned.get(tabId), false);
});
chrome.tabs.onUpdated.addListener((id, changes) => {
  if (changes.status === "loading" || changes.url) {
    handles.delete(id);
    bindings.get(owned.get(id))?.driver?.invalidate();
  }
});
chrome.runtime.onMessage.addListener((m, sender, reply) => {
  if (
    sender.id !== chrome.runtime.id ||
    sender.url !== chrome.runtime.getURL("popup.html")
  )
    return;
  void (async () => {
    await connect();
    const [tab] = await chrome.tabs.query({
      active: true,
      currentWindow: true,
    });
    if (m === "stop") await stop();
    if (m === "pick" && tab && allowed(tab)) picked = handle(tab);
    reply({
      name,
      code: profileId?.slice(0, 6),
      online: !!port,
      active: bindings.size,
      available: !!tab && !!allowed(tab),
      picked: !!tab && !!picked && handles.get(tab.id)?.id === picked,
    });
  })();
  return true;
});
chrome.runtime.onInstalled.addListener(connect);
chrome.runtime.onStartup.addListener(connect);
chrome.alarms.onAlarm.addListener(connect);
void connect();
