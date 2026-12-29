import { actionManager } from "./actions.js";
import { installActivity } from "./activity.js";
import { ActionError, check, safeName, webOrigin } from "./common.js";
import { observeBindings, releasePolicy, resetRules } from "./pages.js";
import { controller } from "./driver.js";
import { installFormEnter } from "./enter.js";

const host =
  chrome.runtime.id === "hhgdkphkgelbkkpkmhipademihjdgfcd"
    ? "ai.okou.chrome.dev"
    : "ai.okou.chrome";
const bindings = new Map();
const owned = new Map();
const captures = new Map();
const handles = new Map();
const groups = new Map();
let grouping = Promise.resolve();
async function groupTab(tab, thread, title, guard) {
  const key = thread && tab.windowId + "/" + thread;
  const groupId = key && groups.get(key);
  const group = groupId != null && (await chrome.tabGroups.get(groupId));
  const live = await chrome.tabs.get(tab.id);
  guard();
  check(
    live && !live.active && live.windowId === tab.windowId,
    "New tab changed. Inspect it before continuing.",
  );
  if (group && group.windowId === tab.windowId) {
    await chrome.tabs.group({ tabIds: [tab.id], groupId });
    return;
  }
  // Chrome otherwise moves the new tab into the foreground window's group.
  const created = await chrome.tabs.group({
    tabIds: [tab.id],
    createProperties: { windowId: tab.windowId },
  });
  if (key) groups.set(key, created);
  const task = safeName(title).trim();
  await chrome.tabGroups.update(created, {
    title: task ? "Okou · " + task : "Okou",
    color: "blue",
    collapsed: false,
  });
}
async function groupBackground(tab, group, title, guard) {
  const next = grouping.then(() => groupTab(tab, group, title, guard));
  grouping = next.catch(() => {});
  await next;
}
chrome.tabGroups.onRemoved.addListener(({ id }) => {
  for (const [key, saved] of groups) if (saved === id) groups.delete(key);
});
let picked;
let port;
let name = "";
let profileId;
let connecting = false;
let pending = 0;
let checkingUpdate = false;

function status() {
  port?.postMessage({
    kind: "status",
    active: bindings.size + actions.active(),
    name,
  });
}
function allowed(tab) {
  return (
    tab &&
    !tab.incognito &&
    tab.id != null &&
    webOrigin(tab.url) &&
    !tab.pendingUrl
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
    .map(describe);
}
function describe(tab) {
  const id = handle(tab);
  return {
    id,
    origin: webOrigin(tab.url),
    active: tab.active,
    picked: picked === id,
    busy: owned.has(tab.id),
    opener: handles.get(tab.openerTabId)?.id,
  };
}
function held(run) {
  return [...bindings.values()].filter((b) => b.run === run && b.attached);
}
async function createTab(windowId, url, guard, owner) {
  guard();
  let tab = await chrome.tabs.create({ active: false, windowId, url });
  if (owner) {
    await groupBackground(tab, owner.group, owner.title, guard);
    tab = await chrome.tabs.get(tab.id);
  }
  const deadline = Date.now() + 15000;
  while (
    (!allowed(tab) || tab.status !== "complete") &&
    Date.now() < deadline
  ) {
    guard();
    await new Promise((resolve) => setTimeout(resolve, 100));
    tab = await chrome.tabs.get(tab.id);
    check(tab, "Tab closed. Check the new tab before continuing.");
  }
  const frame = await chrome.webNavigation.getFrame({
    tabId: tab.id,
    frameId: 0,
  });
  const live = await chrome.tabs.get(tab.id);
  guard();
  const ready =
    allowed(live) &&
    (!owner || live.windowId === windowId) &&
    live.status === "complete" &&
    frame?.url === live.url &&
    !frame.errorOccurred;
  const result = {
    opened: true,
    ready: !!ready,
    origin: webOrigin(live.url),
    tab: ready ? handle(live) : null,
  };
  if (!ready)
    result.reason =
      "The new tab did not load or changed. Inspect it before continuing.";
  if (owner && ready) owner.opened = { id: live.id, tab: result.tab };
  return result;
}

async function openBackground(b, url, guard, reference) {
  b.opened = undefined;
  check(typeof url === "string" && webOrigin(url), "Unsupported link.");
  const source = await chrome.tabs.get(b.tabId);
  guard();
  check(allowed(source), "Check the source tab again.");
  const sourceId = handle(source);
  check(
    !reference || sourceId === reference,
    "Tab changed. Check the source again.",
  );
  function checkSource() {
    guard();
    check(
      handles.get(b.tabId)?.id === sourceId,
      "Source changed while opening. Inspect the tabs before continuing.",
    );
  }
  return createTab(source.windowId, url, checkSource, b);
}

// A port belongs to one binding and one document. Closing the port also
// clears the overlay if the service worker or native connection goes away.
chrome.runtime.onConnect.addListener((channel) => {
  const { tab, frameId, documentId } = channel.sender;
  const b = bindings.get(owned.get(tab?.id));
  if (
    !b?.attached ||
    !b.activityKey ||
    frameId !== 0 ||
    b.document !== documentId ||
    channel.name !== b.activityKey
  ) {
    channel.disconnect();
    return;
  }
  b.channel?.disconnect();
  b.channel = channel;
  channel.onMessage.addListener((message) => {
    if (b.channel === channel) b.driver?.confirmClick(message?.click);
  });
  channel.onDisconnect.addListener(() => {
    if (b.channel === channel) b.channel = undefined;
  });
});
async function showActivity(b, page) {
  const { tabId } = b;
  try {
    const doc =
      page ?? (await chrome.webNavigation.getFrame({ tabId, frameId: 0 }));
    if (
      !doc?.documentId ||
      doc.errorOccurred ||
      !webOrigin(doc.url) ||
      bindings.get(owned.get(tabId)) !== b ||
      (!page && b.document) ||
      b.document === doc.documentId
    )
      return;
    b.channel?.disconnect();
    b.channel = undefined;
    b.document = doc.documentId;
    b.activityKey = crypto.randomUUID();
    await chrome.scripting.executeScript({
      target: { tabId, documentIds: [b.document] },
      world: "ISOLATED",
      func: installActivity,
      args: [b.activityKey],
    });
  } catch {
    // Chrome can deny injection or replace the document during navigation.
    // Never retry an action on a different page to show its indicator.
  }
}

chrome.webNavigation.onCommitted.addListener((page) => {
  const b = bindings.get(owned.get(page.tabId));
  if (b?.attached && page.frameId === 0) void showActivity(b, page);
});

async function hideForCapture(tabId, documentId, hidden) {
  await chrome.scripting.executeScript({
    target: { tabId, documentIds: [documentId] },
    world: "ISOLATED",
    func: function setCaptureMode(hide) {
      const activity = globalThis.okouActivity;
      if (activity) activity.capture(hide);
    },
    args: [hidden],
  });
}
function context(run, current, pin) {
  const belongs = (b) =>
    b && b.run === run && b.attached && bindings.get(owned.get(b.tabId)) === b;
  async function verify(tab, id) {
    const live = await chrome.tabs.get(tab.id);
    current();
    check(
      allowed(live) && handle(live) === id,
      "Tab changed. List tabs again.",
    );
    const b = bindings.get(owned.get(tab.id));
    check(!owned.has(tab.id) || belongs(b), "Tab in use.");
    return live;
  }
  async function tab(id) {
    const entry = [...handles].find(([, saved]) => saved.id === id);
    check(entry, "Tab reference expired. List tabs again.");
    return verify({ id: entry[0] }, id);
  }
  async function bound(id) {
    const target = await tab(id);
    const b = bindings.get(owned.get(target.id));
    check(belongs(b), "Claim this tab using browser use --tab first.");
    pin(b);
    return b;
  }
  async function capture(id, doc, pdf, full) {
    const target = await tab(id);
    const tabId = target.id;
    const existing = bindings.get(owned.get(tabId));
    const owner = crypto.randomUUID();
    let attached = false;
    let hidden = false;
    if (!existing) {
      check(!owned.has(tabId), "Tab busy.");
      owned.set(tabId, owner);
      captures.set(owner, { cancelled: false });
    } else {
      check(belongs(existing), "Tab busy.");
      pin(existing);
    }
    async function recheck() {
      const page = await chrome.webNavigation.getFrame({ tabId, frameId: 0 });
      current();
      check(
        page?.documentId === doc &&
          handles.get(tabId)?.id === id &&
          (existing
            ? belongs(existing)
            : owned.get(tabId) === owner && !captures.get(owner)?.cancelled),
        "Target changed during capture.",
      );
    }
    const send = (method, params = {}) =>
      chrome.debugger.sendCommand({ tabId }, method, params);
    try {
      if (!existing) {
        await chrome.debugger.attach({ tabId }, "1.3");
        attached = true;
      }
      await recheck();
      let clip;
      if (full) {
        const { cssContentSize: size } = await send("Page.getLayoutMetrics");
        check(
          size.width * size.height <= 16000000,
          "Page too large for full capture.",
        );
        clip = { ...size, scale: 1 };
        await recheck();
      }
      if (existing?.channel) {
        await hideForCapture(tabId, doc, true);
        hidden = true;
        await recheck();
      }
      const { data } = pdf
        ? await send("Page.printToPDF", { printBackground: true })
        : await send("Page.captureScreenshot", {
            format: "png",
            captureBeyondViewport: full,
            clip,
          });
      await recheck();
      return data;
    } finally {
      if (hidden && belongs(existing))
        await hideForCapture(tabId, doc, false).catch(() => {});
      if (!existing && owned.get(tabId) === owner) {
        try {
          if (attached) await chrome.debugger.detach({ tabId });
        } finally {
          captures.delete(owner);
          owned.delete(tabId);
        }
      }
    }
  }
  return {
    tab,
    verify,
    describe,
    bound,
    current: belongs,
    capture,
    createTab: (windowId, url) => createTab(windowId, url, current),
    openBackground: (owner, url, ref) =>
      openBackground(owner, url, current, ref),
    opened: () =>
      held(run).flatMap((b) => {
        const source = handles.get(b.tabId)?.id;
        const child = b.opened;
        return source && child && handles.get(child.id)?.id === child.tab
          ? [{ source, tab: child.tab }]
          : [];
      }),
    busy: (id) => owned.has(id),
    eligible: allowed,
    held: () =>
      held(run)
        .map((b) => handles.get(b.tabId)?.id)
        .filter(Boolean),
    async releaseTab(id) {
      const b = await bound(id);
      await release(owned.get(b.tabId));
      return { released: true };
    },
    mark(tab) {
      picked = handle(tab);
      return { picked };
    },
  };
}
const actions = actionManager({
  status,
  context,
  held,
  detach: (run) =>
    Promise.all(
      [...bindings].filter(([, b]) => b.run === run).map(([id]) => release(id)),
    ),
});
observeBindings(owned, bindings);
void resetRules();
async function release(id, detach = true) {
  const capture = captures.get(id);
  if (capture) {
    capture.cancelled = true;
    return;
  }
  const b = bindings.get(id);
  if (!b) return actions.release(id);
  actions.unpin(b);
  // Start restoring focus while this binding still owns the debugger.
  const reset = b.driver?.invalidate(detach);
  bindings.delete(id);
  b.channel?.disconnect();
  if (b.tabId != null && owned.get(b.tabId) === id) {
    try {
      await reset?.catch(() => {});
      if (b.rule) await releasePolicy(b).catch(() => {});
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
  picked = undefined;
  actions.stop();
  for (const capture of captures.values()) capture.cancelled = true;
  await Promise.all([...bindings.keys()].map((id) => release(id)));
}
// tabs.create may resolve before the initial document has committed.
async function blankTab(id) {
  let tab = await chrome.tabs.get(id);
  const limit = Date.now() + 3000;
  while ((!tab.url || tab.status === "loading") && Date.now() < limit) {
    await new Promise((resolve) => setTimeout(resolve, 30));
    tab = await chrome.tabs.get(id);
  }
  if (tab.url !== "about:blank" || tab.pendingUrl)
    throw new Error("Tab changed");
  return tab;
}
// Any activation during creation disqualifies the new tab. Once bound, only
// activation of this tab matters, even if the user switches right back.
let activations = 0;
chrome.tabs.onActivated.addListener(({ tabId }) => {
  activations++;
  const id = owned.get(tabId);
  const binding = bindings.get(id);
  binding?.driver?.takeOver().catch(() => release(id));
  if (binding) binding.enterWorld = undefined;
  for (const b of bindings.values())
    if (b.tabId == null || b.tabId === tabId) b.backgroundOnly = false;
});
async function bind({ binding: id, tab: reference, group, run, title }) {
  if (bindings.has(id)) throw new Error("Already bound");
  if (run) actions.register(run, group);
  const initialActivations = activations;
  const b = { run, group, title };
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
      b.backgroundOnly = true;
      tab = await chrome.tabs.create({
        windowId: window.id,
        active: false,
        url: "about:blank",
      });
      tab = await blankTab(tab.id);
      await groupBackground(tab, group, title, () =>
        check(current(), "Tab released."),
      );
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
    if (actual.active) b.backgroundOnly = false;
    if (
      reference
        ? !allowed(actual) || handle(actual) !== reference
        : actual.url !== "about:blank" || actual.pendingUrl
    )
      throw new Error("Tab changed");
    b.driver = controller(
      tab.id,
      current,
      (point) => {
        try {
          b.channel?.postMessage(point);
        } catch {
          // Navigation can close the indicator before the debugger responds.
          b.channel = undefined;
        }
      },
      async (url, guard) => {
        const result = await openBackground(b, url, guard);
        check(result.ready, result.reason);
      },
      async (full, guard) => {
        const page = await chrome.webNavigation.getFrame({
          tabId: b.tabId,
          frameId: 0,
        });
        const target = await chrome.tabs.get(b.tabId);
        guard();
        check(page?.documentId && allowed(target) && owned.get(b.tabId) === id);
        const ctx = context(run, guard, (owner) => check(owner === b));
        return ctx.capture(handle(target), page.documentId, false, full);
      },
      () => b.enterWorld,
    );
    await chrome.debugger.sendCommand({ tabId: tab.id }, "Page.enable");
    if (!current()) throw new Error("Tab released");
    await chrome.debugger.sendCommand({ tabId: tab.id }, "Log.enable");
    if (!current()) throw new Error("Tab released");
    if (!reference && !actual.active && activations === initialActivations) {
      // Failure to install the early guard leaves the binding usable for
      // explicit actions with the same restrictions as an existing tab.
      const world = await installFormEnter(tab.id).catch(() => undefined);
      if (!current()) throw new Error("Tab released");
      if (activations === initialActivations) b.enterWorld = world;
    }
    if (webOrigin(actual.url)) await showActivity(b);
    if (!current()) throw new Error("Tab released");
    status();
    return {
      origin: webOrigin(actual.url) ?? "about:blank",
      background: !actual.active,
      pageDriver: 1,
      safeFormEnter: true,
    };
  } catch (e) {
    await release(id);
    throw e;
  }
}
async function request(m) {
  switch (m.kind) {
    case "action":
    case "continue":
      return actions.request(m);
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
        (tab.pendingUrl && !webOrigin(tab.pendingUrl)) ||
        (tab.url !== "about:blank" && !webOrigin(tab.url))
      ) {
        await release(m.binding);
        return { closed: true, error: "Unsupported page" };
      }
      // The CLI probes the frame immediately after a press. Keep the binding
      // during a web navigation, but never run a command on a pending page.
      if (tab.pendingUrl) return { error: "NAVIGATION_PENDING" };
      if (m.method === "Okou.readSnapshotChunk")
        return b.driver.readSnapshotChunk(m.params);
      if (tab.active) b.backgroundOnly = false;
      return {
        result: await b.driver.execute(m.method, m.params, {
          backgroundOnly: b.backgroundOnly,
          background: !tab.active,
        }),
      };
    }
  }
  throw new Error("Unknown command");
}
async function receive(source, m) {
  if (source !== port) return;
  let body;
  try {
    body = await request(m);
  } catch (error) {
    // Debugger errors can include private URLs or page content.
    if (
      m.kind === "cdp" &&
      error instanceof ActionError &&
      (m.method === "Input.insertText" ||
        m.method === "Input.dispatchMouseEvent" ||
        (m.method === "Input.dispatchKeyEvent" &&
          ["FORM_ENTER_UNSUPPORTED", "ENTER_UNCONFIRMED"].includes(
            error.message,
          )))
    )
      body = { error: error.message };
    else
      body = {
        error:
          m.kind === "bind"
            ? "Tab unavailable, changed or already controlled"
            : "Action unavailable. Check the page before continuing.",
      };
  }
  if (source !== port || !m.id) return;
  const reply = { id: m.id, body };
  if (new TextEncoder().encode(JSON.stringify(reply)).length > 1000000) {
    const driver = bindings.get(m.binding)?.driver;
    reply.body =
      m.kind === "cdp" &&
      ["Accessibility.getFullAXTree", "Page.captureScreenshot"].includes(
        m.method,
      ) &&
      m.params?.okouSnapshotChunks === true &&
      driver
        ? driver.startSnapshot(body.result)
        : { error: "Response exceeds the Chrome message limit" };
  }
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
    await chrome.alarms.create("cleanup", { periodInMinutes: 1 });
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
    source.onMessage.addListener(async (message) => {
      pending++;
      try {
        await receive(source, message);
      } finally {
        pending--;
      }
    });
    source.postMessage({
      profileId,
      name,
      protocol: 2,
      version: chrome.runtime.getManifest().version,
    });
  } finally {
    connecting = false;
  }
}
chrome.debugger.onDetach.addListener(
  ({ tabId }) => void release(owned.get(tabId), false),
);
chrome.tabs.onRemoved.addListener((tabId) => {
  handles.delete(tabId);
  void release(owned.get(tabId), false);
});
chrome.tabs.onUpdated.addListener((id, changes) => {
  if (changes.status === "loading" || changes.url) {
    handles.delete(id);
    const binding = owned.get(id);
    const b = bindings.get(binding);
    if (b) b.opened = undefined;
    b?.driver?.invalidate().catch(() => release(binding));
  }
});
chrome.runtime.onMessage.addListener((m, sender, reply) => {
  if (
    sender.id !== chrome.runtime.id ||
    !["popup.html", "panel.html"].some(
      (file) => sender.url === chrome.runtime.getURL(file),
    )
  )
    return;
  void (async () => {
    const [tab] = await chrome.tabs.query({
      active: true,
      currentWindow: true,
    });
    if (m === "stop") await stop();
    if (m === "pick" && allowed(tab)) picked = handle(tab);
    if (
      m?.kind === "stopTask" &&
      sender.url === chrome.runtime.getURL("panel.html")
    )
      await actions.stopTask(m.run);
    reply({
      name,
      code: profileId?.slice(0, 6),
      online: !!port,
      active: bindings.size + actions.active(),
      available: !!tab && !!allowed(tab),
      picked: !!tab && !!picked && handles.get(tab.id)?.id === picked,
      ...actions.state(),
    });
  })().catch(() =>
    reply({ error: "Request unavailable. Open the extension again." }),
  );
  return true;
});

function idle() {
  return (
    !connecting &&
    !pending &&
    !bindings.size &&
    !owned.size &&
    !captures.size &&
    actions.idle() &&
    !(picked && [...handles.values()].some((tab) => tab.id === picked))
  );
}

// The Desktop builder emits three unsigned 16-bit components.
function versionNumber(version) {
  if (
    typeof version !== "string" ||
    !/^(0|[1-9]\d{0,4})(\.(0|[1-9]\d{0,4})){2}$/.test(version)
  )
    return 0;
  const parts = version.split(".").map(Number);
  if (parts.some((part) => part > 65535)) return 0;
  return parts.reduce((n, part) => n * 65536 + part, 0);
}

async function hasUpdate() {
  try {
    const self = await chrome.management.getSelf();
    if (!self.enabled || self.installType !== "development") return false;
    const current = chrome.runtime.getManifest();
    const response = await fetch(chrome.runtime.getURL("manifest.json"), {
      cache: "no-store",
    });
    if (!response.ok) return false;
    const next = await response.json();
    const version = versionNumber(current.version);
    return (
      !!current.key &&
      current.key === next.key &&
      current.manifest_version === next.manifest_version &&
      current.background.service_worker === next.background?.service_worker &&
      current.minimum_chrome_version === next.minimum_chrome_version &&
      // Leave permission changes to a manual reload.
      [
        "permissions",
        "host_permissions",
        "optional_permissions",
        "optional_host_permissions",
      ].every(
        (key) => JSON.stringify(current[key]) === JSON.stringify(next[key]),
      ) &&
      version > 0 &&
      versionNumber(next.version) > version
    );
  } catch {
    // Desktop may be replacing the bundle. Keep the existing worker online.
    return false;
  }
}

chrome.runtime.onInstalled.addListener(connect);
chrome.runtime.onStartup.addListener(connect);
chrome.alarms.onAlarm.addListener(async () => {
  actions.prune();
  if (checkingUpdate || chrome.extension.inIncognitoContext) return;
  if (idle()) {
    checkingUpdate = true;
    const update = await hasUpdate();
    checkingUpdate = false;
    // A request can arrive while the manifest is being read.
    if (update && idle()) {
      chrome.runtime.reload();
      return;
    }
  }
  await connect();
});
void connect();
