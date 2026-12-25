import { check, decode, integer, list, text, webOrigin } from "./common.js";

const target = "tab frame?";
const locator = target + " selector? role? text? index?";
export const pages = {
  "tabs.context": target,
  "tabs.read": target + " limit?",
  "tabs.readMany": "tabs limit?",
  "page.read": target + " limit?",
  "page.frames": "tab",
  "page.snapshot": target,
  "page.query": locator,
  "page.extract": locator,
  "page.logs": "tab",
  "page.screenshot": "tab full?",
  "element.screenshot": "tab selector? text? role? index?",
  "element.openBackground": locator,
  "element.click": locator,
  "element.dblclick": locator,
  "element.check": locator + " checked",
  "element.select": locator + " values",
  "element.fill": locator + " value",
  "element.drag": locator + " to",
  "element.wait": locator + " visible? timeout?",
  "input.key": locator + " key",
  "input.scroll": target + " x y",
  "input.move": target + " x y",
  "input.click": target + " x y",
  "events.wait": "tab timeout?",
  "viewport.set": "tab width height",
  "viewport.reset": "tab",
  "dialog.get": "tab",
  "dialog.respond": "tab accept",
  "network.policy": "tab block",
};

// Chrome serializes this function for isolated actions and the driver's fixed
// click on a snapshot node. A resolved URL stays inside the extension.
export function documentAction(op, a) {
  function navigation(el) {
    const explicit = op === "element.openBackground";
    const link = el.closest("a[href],area[href]");
    const unsafe = { dispatched: false, skipped: "unsafe-navigation" };
    const baseTarget = () =>
      el.ownerDocument.querySelector("base[target]")?.getAttribute("target");
    function opensWindow(target) {
      return (
        !!target && !["_self", "_top", "_parent"].includes(target.toLowerCase())
      );
    }
    const handler = el.closest("[onclick],[onmousedown],[onmouseup]");
    if (
      handler &&
      ["onclick", "onmousedown", "onmouseup"].some((name) =>
        /\bopen\s*\(/.test(handler.getAttribute(name)),
      )
    )
      return unsafe;
    if (!link) {
      if (explicit) return unsafe;
      const control = el.closest("button,input,label,textarea");
      const field = control?.control ?? control;
      const form = field?.form;
      if (!form) return;
      const submit = ["submit", "image"].includes(field.type)
        ? field
        : a.key === "Enter" && field.localName === "input"
          ? Array.from(
              field
                .getRootNode()
                .querySelectorAll("button:default,input:default"),
            ).find(
              (button) =>
                button.form === form &&
                ["submit", "image"].includes(button.type),
            )
          : null;
      if (
        (submit || a.key === "Enter") &&
        opensWindow(
          submit?.getAttribute("formtarget") ||
            form.getAttribute("target") ||
            baseTarget(),
        )
      )
        return unsafe;
      return;
    }
    // As in Blink, an empty anchor target inherits the document's base target.
    const target = link.getAttribute("target") || baseTarget() || "";
    if (
      !(link instanceof HTMLAnchorElement || link instanceof HTMLAreaElement) ||
      !["https:", "http:"].includes(link.protocol) ||
      link.username ||
      link.password ||
      link.hasAttribute("download") ||
      link.getAttribute("aria-disabled") === "true"
    )
      return unsafe;
    if (!explicit && !opensWindow(target)) return;
    if (
      handler ||
      (opensWindow(target) && target.toLowerCase() !== "_blank") ||
      op === "element.dblclick" ||
      op === "input.key" ||
      op === "element.check" ||
      window !== window.top ||
      link.matches(
        '[ping],[referrerpolicy],[attributionsrc],[rel~="opener" i],[windowfeatures]',
      ) ||
      !link.getAttribute("href")?.trim()
    )
      return unsafe;
    return { backgroundUrl: link.href };
  }

  // A driver node can resolve outside the extension's isolated world.
  // Only trust our own edit tracker in the extension context.
  const activity =
    op.startsWith("driver.") && !a.isolated
      ? undefined
      : globalThis.okouActivity;
  const visual = (kind, x, y, rect) => activity?.show({ kind, x, y, rect });
  function editing(node) {
    const field = node.closest("label")?.control ?? node;
    return (
      field.matches("input,textarea,select,[contenteditable=true]") &&
      (activity?.editing(
        field,
        op === "element.fill" ||
          op === "driver.key" ||
          (op === "driver.click" &&
            field.matches("input[type=checkbox],input[type=radio]")),
      ) ??
        field.matches(":focus,:user-valid,:user-invalid"))
    );
  }
  function skipEdit() {
    visual("skip");
    return { dispatched: false, skipped: "user-edit" };
  }
  if (op === "driver.key") {
    // Form controls use virtual focus. A native click can move focus again
    // in a page handler, so it only binds keys while its target owns focus.
    const hasFocus = () =>
      this.matches("input,textarea,select") ||
      this.ownerDocument.activeElement === this;
    if (
      !this.isConnected ||
      !hasFocus() ||
      this.matches(
        ":disabled,[aria-disabled=true],input[type=file],input[type=password],input[autocomplete~=one-time-code],input[autocomplete~=current-password],input[autocomplete~=new-password]",
      ) ||
      editing(this)
    )
      return skipEdit();
    if (a.key === "Enter" && this.localName === "input" && this.form) {
      if (
        !a.formEnter ||
        !activity?.written.has(this) ||
        !document.hidden ||
        this.readOnly ||
        !["text", "search", "url", "tel", "email", "number"].includes(
          this.type,
        ) ||
        navigation(this)
      )
        return { dispatched: false, skipped: "form-enter" };
      activity.enterFocus = this;
      return { nativeEnter: true };
    }
    if ((a.key === "Enter" || a.key === " ") && navigation(this)) return null;
    const dispatch = (type) =>
      hasFocus() &&
      this.dispatchEvent(
        new KeyboardEvent(type, {
          key: a.key,
          code: a.key === " " ? "Space" : a.key,
          bubbles: true,
          cancelable: true,
          composed: true,
        }),
      );
    dispatch("keydown");
    if (this.isConnected) dispatch("keyup");
    return { dispatched: true };
  }
  if (op === "driver.click") {
    const hit = this.ownerDocument.elementFromPoint(a.x, a.y);
    if (
      !this.isConnected ||
      !hit ||
      !(hit === this || this.contains(hit) || hit.control === this) ||
      this.matches(":disabled,[aria-disabled=true]")
    )
      return null;
    if (editing(this) || (hit !== this && editing(hit))) return skipEdit();
    const route = navigation(hit);
    if (route) return route;
    // A tab-scoped native press provides trusted pointer events even in a
    // background renderer. Check delivery without ever replaying a click.
    if (
      !this.matches("input,textarea,select") ||
      (a.fileChooser && this.matches("input[type=file]"))
    ) {
      if (!activity) return null;
      const { activeElement: active, hidden } = this.ownerDocument;
      const leavesField =
        active?.matches("input,textarea,select,iframe") ||
        active?.isContentEditable ||
        !!active?.shadowRoot?.activeElement;
      // An untouched search box can autofocus even in a never-visible tab.
      // Keep drafts, sensitive controls and nested editors protected.
      if (leavesField) {
        const untouched =
          a.backgroundOnly &&
          hidden &&
          active.matches("input,textarea") &&
          ["text", "search", "textarea"].includes(active.type) &&
          active.value === "" &&
          !activity.editing(active) &&
          !activity.written.has(active);
        if (!untouched) return skipEdit();
      }
      activity.clicks.set(this, { id: a.clickId, x: a.x, y: a.y });
      return { native: true };
    }
    // Keep the agent's form controls virtual so the next fill does not
    // mistake our own click for a user's insertion point.
    let delivered = false;
    const receive = () => {
      delivered = true;
    };
    this.addEventListener("click", receive, { capture: true, once: true });
    try {
      const checkbox = this.matches("input[type=checkbox]");
      const before = this.checked;
      this.click();
      // Refuse a cancelled checkbox click at the dispatch boundary. The
      // upstream client otherwise attempts a second DOM click after probing.
      if (checkbox && (!this.isConnected || this.checked === before))
        return null;
      if (delivered && checkbox) activity?.written.add(this);
      return { dispatched: delivered };
    } finally {
      this.removeEventListener("click", receive, true);
    }
  }
  const result = (el) => {
    const rect = el.getBoundingClientRect();
    return {
      tag: el.localName,
      role: el.getAttribute("role"),
      name: (
        el.getAttribute("aria-label") ||
        (!el.matches("input,textarea") && el.innerText) ||
        el.title ||
        ""
      ).slice(0, 240),
      visible:
        el.checkVisibility({
          visibilityProperty: true,
          opacityProperty: true,
        }) &&
        rect.width > 0 &&
        rect.height > 0,
      disabled: el.matches(":disabled,[aria-disabled=true]"),
      checked: el.matches(":checked"),
    };
  };
  const active = document.activeElement;
  const sensitive =
    "input[type=password],input[type=file],input[autocomplete~=one-time-code],input[autocomplete~=current-password],input[autocomplete~=new-password]";
  const controls = "a,button,input:not([type=hidden]),textarea,select,[role]";
  if (op === "tabs.context" || op === "tabs.read" || op === "page.read") {
    visual("read");
    return {
      title: document.title.slice(0, 512),
      selection: active?.matches("input,textarea")
        ? ""
        : getSelection()?.toString().slice(0, 4096),
      state: document.readyState,
      text:
        op === "tabs.context"
          ? undefined
          : document.body.innerText.slice(0, a.limit),
    };
  }
  if (op === "page.snapshot") {
    visual("read");
    return {
      items: Array.from(document.querySelectorAll(controls))
        .slice(0, 200)
        .map(result),
    };
  }
  if (op === "input.scroll") {
    visual("scroll");
    scrollBy({ left: a.x, top: a.y, behavior: "instant" });
    return { x: scrollX, y: scrollY };
  }
  if (op === "input.click" || op === "input.move") {
    function targetAtPoint() {
      const el = document.elementFromPoint(a.x, a.y);
      return el?.closest(sensitive + ",:disabled,[aria-disabled=true]")
        ? null
        : el;
    }
    const el = targetAtPoint();
    if (!el) return null;
    if (op === "input.click") {
      if (activity?.finishEdit(el) && targetAtPoint() !== el) return null;
      if (editing(el)) return skipEdit();
    }
    visual(op === "input.move" ? "move" : "click", a.x, a.y);
    if (op === "input.move")
      el.dispatchEvent(
        new MouseEvent("mousemove", {
          bubbles: true,
          clientX: a.x,
          clientY: a.y,
        }),
      );
    else {
      const route = navigation(el);
      if (route) return route;
      el.click();
    }
    return { dispatched: true };
  }
  const roles = {
    button: "button",
    link: "a[href]",
    textbox: "textarea,input[type=text],input:not([type])",
    checkbox: "input[type=checkbox]",
    combobox: "select",
    heading: "h1,h2,h3,h4,h5,h6",
  };
  const candidates = Array.from(
    document.querySelectorAll(
      a.selector || (a.role ? controls + ",h1,h2,h3,h4,h5,h6" : controls),
    ),
  );
  const matches = candidates.filter(
    (el) =>
      el !== activity?.host &&
      (!a.role ||
        el.getAttribute("role") === a.role ||
        (Object.hasOwn(roles, a.role) && el.matches(roles[a.role]))) &&
      (!a.text || result(el).name.includes(a.text)),
  );
  if (op === "page.extract" || op === "page.query")
    return {
      total: matches.length,
      items: matches.slice(0, 100).map((el) => ({
        ...result(el),
        text:
          op === "page.extract" && !el.matches("textarea,input")
            ? el.innerText?.slice(0, 1024)
            : undefined,
      })),
    };
  const el = matches[a.index ?? 0];
  if (op === "element.wait") return { visible: !!el && result(el).visible };
  if (
    !el ||
    (matches.length !== 1 && a.index === undefined) ||
    !result(el).visible ||
    el.closest(sensitive)
  )
    return null;
  const rect = el.getBoundingClientRect();
  if (op === "element.screenshot")
    return {
      x: rect.left,
      y: rect.top,
      width: rect.width,
      height: rect.height,
      viewportWidth: innerWidth,
      viewportHeight: innerHeight,
    };
  if (result(el).disabled) return null;
  if (editing(el)) return skipEdit();
  if (
    [
      "element.fill",
      "element.click",
      "element.dblclick",
      "element.check",
      "element.select",
    ].includes(op) &&
    activity?.finishEdit(el)
  ) {
    const state = result(el);
    if (
      !el.isConnected ||
      el.closest(sensitive) ||
      !state.visible ||
      state.disabled
    )
      return null;
    if (editing(el)) return skipEdit();
  }
  const point = (kind) =>
    visual(kind, rect.left + rect.width / 2, rect.top + rect.height / 2, rect);
  if (
    [
      "element.openBackground",
      "element.click",
      "element.dblclick",
      "element.check",
    ].includes(op) ||
    (op === "input.key" && ["Enter", " "].includes(a.key))
  ) {
    const route = navigation(el);
    if (route) {
      point(route.backgroundUrl ? "click" : "skip");
      return route;
    }
  }
  switch (op) {
    case "element.click":
      point("click");
      el.click();
      break;
    case "element.dblclick":
      point("click");
      el.click();
      el.click();
      el.dispatchEvent(
        new MouseEvent("dblclick", { bubbles: true, detail: 2 }),
      );
      break;
    case "element.check":
      if (!el.matches("input[type=checkbox],input[type=radio]")) return null;
      if (el.checked !== a.checked) {
        point("click");
        el.click();
      }
      return { checked: el.checked };
    case "element.select": {
      if (
        !(el instanceof HTMLSelectElement) ||
        (!el.multiple && a.values.length !== 1)
      )
        return null;
      const options = Array.from(el.options);
      if (
        !a.values.every((v) =>
          options.some((opt) => opt.value === v && !opt.disabled),
        )
      )
        return null;
      point("click");
      for (const opt of options) opt.selected = a.values.includes(opt.value);
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
      return { selected: el.selectedOptions.length };
    }
    case "element.fill": {
      if (!el.matches("textarea,input") || el.readOnly) return null;
      const numeric = el.type === "number";
      if (numeric) {
        const probe = el.cloneNode(false);
        probe.value = a.value;
        if (probe.value !== a.value) return { skipped: "invalid-number" };
      }
      point("type");
      const before = el.value;
      el.value = a.value;
      const changed = el.value !== before;
      activity?.written.add(el);
      el.dispatchEvent(new Event("input", { bubbles: true }));
      if (changed) el.dispatchEvent(new Event("change", { bubbles: true }));
      if (
        numeric &&
        (!el.isConnected || el.type !== "number" || el.value !== a.value)
      )
        return { changed: true };
      if (changed) activity?.recordEdit(el, false);
      break;
    }
    case "input.key":
      point("type");
      for (const type of ["keydown", "keyup"])
        el.dispatchEvent(
          new KeyboardEvent(type, {
            key: a.key,
            bubbles: true,
            cancelable: true,
          }),
        );
      break;
    case "element.drag": {
      const targets = document.querySelectorAll(a.to);
      if (targets.length !== 1 || !result(targets[0]).visible) return null;
      if (editing(targets[0])) return skipEdit();
      point("move");
      const dataTransfer = new DataTransfer();
      for (const type of [
        "dragstart",
        "dragenter",
        "dragover",
        "drop",
        "dragend",
      ]) {
        const node =
          type === "dragstart" || type === "dragend" ? el : targets[0];
        node.dispatchEvent(
          new DragEvent(type, {
            bubbles: true,
            cancelable: true,
            dataTransfer,
          }),
        );
      }
      break;
    }
    default:
      return null;
  }
  return { dispatched: true };
}

function selector(s) {
  // Restrict selectors to tag, class, id, descendant and child combinators.
  check(
    /^[a-zA-Z0-9_#.* >-]+$/.test(text(s, 180)),
    "Use a simple tag, class or ID selector.",
  );
  return s;
}
export async function documentTarget(ctx, a) {
  const tab = await ctx.tab(a.tab);
  const frame = a.frame ? ctx.scope.get("frame", a.frame) : null;
  check(!frame || (frame.tab === a.tab && frame.tabId === tab.id));
  const doc = await chrome.webNavigation.getFrame({
    tabId: tab.id,
    frameId: frame?.id ?? 0,
  });
  const origin = webOrigin(doc?.url);
  check(
    origin &&
      !doc.errorOccurred &&
      doc.documentId &&
      (!frame || doc.documentId === frame.doc) &&
      (frame || doc.url === tab.url),
    "Document changed. List tabs and frames again.",
  );
  check(
    await chrome.permissions.contains({ origins: [origin + "/*"] }),
    "Allow this website in Chrome's extension settings.",
  );
  await ctx.verify(tab, a.tab);
  return { tabId: tab.id, doc: doc.documentId, origin };
}
export async function inject(ctx, a, func, args, expected) {
  const page = await documentTarget(ctx, a);
  check(
    !expected || expected === page.doc,
    "Document changed. Review the target again.",
  );
  ctx.check();
  const [response] = await chrome.scripting.executeScript({
    target: { tabId: page.tabId, documentIds: [page.doc] },
    world: "ISOLATED",
    func,
    args,
  });
  ctx.check();
  check(
    response?.documentId === page.doc && response.result != null,
    "Target unavailable or ambiguous. Check the page and selector.",
  );
  return response.result;
}

let creating;
async function crop(data, rect) {
  check(
    rect.x >= 0 &&
      rect.y >= 0 &&
      rect.x + rect.width <= rect.viewportWidth &&
      rect.y + rect.height <= rect.viewportHeight,
    "Scroll the entire element into view first.",
  );
  if (!creating)
    creating = (async () => {
      if (!(await chrome.offscreen.hasDocument()))
        await chrome.offscreen.createDocument({
          url: "offscreen.html",
          reasons: ["BLOBS"],
          justification:
            "Crop a selected element from its task tab without capturing the active window.",
        });
    })().finally(() => {
      creating = undefined;
    });
  await creating;
  const result = await chrome.runtime.sendMessage({ kind: "crop", data, rect });
  check(typeof result === "string", "Could not crop the screenshot.");
  return result;
}
async function capture(ctx, a, op) {
  const doc = await documentTarget(ctx, a);
  const rect =
    op === "element.screenshot"
      ? await inject(ctx, a, documentAction, [op, a], doc.doc)
      : null;
  const pdf = op === "content.export";
  const data = await ctx.capture(a.tab, doc.doc, pdf, a.full === true);
  return {
    bytes: decode(rect ? await crop(data, rect) : data),
    mime: pdf ? "application/pdf" : "image/png",
  };
}

export function observeBindings(owned, bindings) {
  chrome.debugger.onEvent.addListener((source, method, params) => {
    const b = bindings.get(owned.get(source.tabId));
    if (!b?.attached) return;
    b.driver?.observe(method, params, source.sessionId);
    if (method === "Page.javascriptDialogOpening")
      b.dialog = { type: params.type, origin: webOrigin(params.url) };
    if (method === "Page.javascriptDialogClosed") b.dialog = undefined;
    if (method === "Log.entryAdded" || method === "Runtime.exceptionThrown") {
      const logs = (b.logs ??= []);
      logs.push({
        time: Date.now(),
        source: params.entry?.source ?? "javascript",
        level: params.entry?.level ?? "error",
      });
      if (logs.length > 100) logs.shift();
    }
  });
}

// Serialize rule changes, including teardown during a pending update.
let rules = Promise.resolve();
function updateRules(action) {
  const next = rules.then(action);
  rules = next.catch(() => {});
  return next;
}
export function resetRules() {
  return updateRules(async () => {
    const dnr = chrome.declarativeNetRequest;
    const old = await dnr.getSessionRules();
    if (old.length)
      await dnr.updateSessionRules({ removeRuleIds: old.map((r) => r.id) });
  });
}
export function releasePolicy(b) {
  if (!b.rule) return;
  return updateRules(() =>
    chrome.declarativeNetRequest.updateSessionRules({
      removeRuleIds: [b.rule],
    }),
  );
}
async function boundAction(ctx, op, a) {
  const b = await ctx.bound(a.tab);
  const send = (method, args) =>
    chrome.debugger.sendCommand({ tabId: b.tabId }, method, args);
  switch (op) {
    case "page.logs":
      return { items: b.logs ?? [] };
    case "dialog.get":
      return { dialog: b.dialog ?? null };
    case "dialog.respond": {
      check(
        b.dialog && typeof a.accept === "boolean" && b.dialog === ctx.dialog,
        "Dialog has changed.",
      );
      ctx.check();
      await send("Page.handleJavaScriptDialog", { accept: a.accept });
      return { dispatched: true };
    }
    case "viewport.set":
      await send("Emulation.setDeviceMetricsOverride", {
        width: integer(a.width, 4096, 200),
        height: integer(a.height, 4096, 200),
        deviceScaleFactor: 1,
        mobile: false,
      });
      return { applied: true };
    case "viewport.reset":
      await send("Emulation.clearDeviceMetricsOverride", {});
      return { reset: true };
    case "network.policy": {
      check(
        Array.isArray(a.block) &&
          a.block.length <= 3 &&
          a.block.every((x) => ["image", "media", "font"].includes(x)),
      );
      const id = b.tabId + 1;
      b.rule = id;
      return updateRules(async () => {
        ctx.check();
        check(ctx.current(b), "Tab released.");
        const rule = {
          id,
          action: { type: "block" },
          condition: {
            tabIds: [b.tabId],
            resourceTypes: [...new Set(a.block)],
          },
        };
        await chrome.declarativeNetRequest.updateSessionRules({
          removeRuleIds: [id],
          addRules: a.block.length ? [rule] : [],
        });
        return { blocked: a.block };
      });
    }
  }
}

const pause = () => new Promise((resolve) => setTimeout(resolve, 200));
export async function performPage(ctx, op, a) {
  if (op === "tabs.readMany") {
    const tabs = list(a.tabs, 8);
    const limit = integer(a.limit ?? 8000, 16000, 1);
    return {
      items: await Promise.all(
        tabs.map(async (tab) => {
          try {
            return {
              tab,
              result: await performPage(ctx, "tabs.read", { tab, limit }),
            };
          } catch {
            return { tab, error: "Tab changed, busy or unavailable." };
          }
        }),
      ),
    };
  }
  if (op === "page.frames") {
    const tab = await ctx.tab(a.tab);
    const frames = await chrome.webNavigation.getAllFrames({ tabId: tab.id });
    await ctx.verify(tab, a.tab);
    return {
      items: frames
        .filter((f) => !f.errorOccurred && webOrigin(f.url))
        .slice(0, 100)
        .map((f) => ({
          frame: ctx.scope.save("frame", {
            id: f.frameId,
            tabId: tab.id,
            tab: a.tab,
            doc: f.documentId,
          }),
          main: f.frameId === 0,
          origin: webOrigin(f.url),
        })),
    };
  }
  if (op === "events.wait") {
    const tab = await ctx.tab(a.tab);
    const until = Date.now() + integer(a.timeout ?? 5000, 60000, 1);
    do {
      ctx.check();
      const current = await chrome.tabs.get(tab.id);
      if (ctx.eligible(current) && current.status === "complete") {
        const frame = await chrome.webNavigation.getFrame({
          tabId: tab.id,
          frameId: 0,
        });
        check(
          frame && !frame.errorOccurred && frame.url === current.url,
          "The page could not load.",
        );
        return ctx.describe(current);
      }
      await pause();
    } while (Date.now() < until);
    check(false, "Page did not finish loading.");
  }
  if (
    [
      "network.policy",
      "page.logs",
      "dialog.get",
      "dialog.respond",
      "viewport.set",
      "viewport.reset",
    ].includes(op)
  )
    return boundAction(ctx, op, a);
  if (a.selector !== undefined) selector(a.selector);
  if (a.role !== undefined) text(a.role, 48);
  if (a.text !== undefined) text(a.text);
  if (a.index !== undefined) integer(a.index, 5000);
  if (op === "element.check") check(typeof a.checked === "boolean");
  if (op === "element.select") list(a.values, 64).forEach((v) => text(v));
  if (op === "element.fill")
    check(typeof a.value === "string" && a.value.length <= 16000);
  if (op === "element.drag") selector(a.to);
  if (op === "input.key")
    check(
      [
        "Enter",
        "Escape",
        "Tab",
        "ArrowDown",
        "ArrowUp",
        "ArrowLeft",
        "ArrowRight",
        " ",
      ].includes(a.key),
    );
  if (op.startsWith("input.") && op !== "input.key") {
    for (const n of [a.x, a.y])
      integer(n, 20000, op === "input.scroll" ? -20000 : 0);
  }
  if (op.endsWith(".screenshot") || op === "content.export")
    return capture(ctx, a, op);
  if (op === "tabs.read" || op === "page.read")
    a.limit = integer(a.limit ?? 24000, 100000, 1);
  if (op === "element.wait") {
    const until = Date.now() + integer(a.timeout ?? 5000, 60000, 1);
    do {
      const result = await inject(ctx, a, documentAction, [op, a]);
      if (result.visible === (a.visible ?? true)) return result;
      await pause();
    } while (Date.now() < until);
    check(false, "Element wait timed out.");
  }
  if (op.startsWith("input.") || op.startsWith("element.")) {
    const owner = await ctx.bound(a.tab);
    const result = await inject(ctx, a, documentAction, [op, a]);
    if (op === "element.fill") {
      check(
        result.skipped !== "invalid-number",
        "Invalid number. Supply a complete number.",
      );
      check(
        !result.changed,
        "Number changed during input. Check the page before continuing.",
      );
    }
    if (Object.hasOwn(result, "backgroundUrl"))
      return ctx.openBackground(owner, result.backgroundUrl, a.tab);
    return result;
  }
  return inject(ctx, a, documentAction, [op, a]);
}
