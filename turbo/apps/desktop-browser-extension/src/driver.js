import {
  ActionError,
  bytesToBase64,
  list,
  renderInputFrame,
  text,
  webOrigin,
} from "./common.js";
import {
  choose,
  controlValue,
  findByName,
  operation,
  point,
  probe,
} from "./agent-browser.js";
import { documentAction } from "./pages.js";
import { chosenInput } from "./files.js";
import { pressEnter } from "./enter.js";

// Chrome's debugger is privileged. Reconstruct every request locally. In
// particular, never evaluate script supplied by the agent or the native host.
const scalar = (value) => ({ result: { type: typeof value, value } });
const choiceKeys = new Map([
  ["Enter", 13],
  ["ArrowUp", 38],
  ["ArrowDown", 40],
]);
const normalize = (code) =>
  typeof code === "string" ? code.replace(/\s+/g, " ").trim() : "";

// The caller can only address a resolved snapshot node. Native editing is
// confined to the isolated world of a bound background tab.
function field({
  isolated,
  background,
  backgroundOnly,
  focus,
  text,
  replace,
  expectedType,
}) {
  const type = this.type;
  if (
    !this.isConnected ||
    (expectedType !== undefined && type !== expectedType) ||
    !this.matches("input,textarea") ||
    [
      "checkbox",
      "radio",
      "button",
      "submit",
      "reset",
      "image",
      "hidden",
    ].includes(type) ||
    this.matches(
      "input[type=password],input[type=file],input[autocomplete~=one-time-code],input[autocomplete~=current-password],input[autocomplete~=new-password],:disabled,[readonly]",
    )
  ) {
    throw new Error("Use native input");
  }
  const activity = isolated ? globalThis.okouActivity : undefined;
  if ((background && !activity) || activity?.sensitive(this)) return false;
  // These are the controls for which Chrome exposes an exact text selection.
  // Number and date controls still require an atomic, validated value.
  const native = background && this.selectionStart != null;
  if (native) {
    if (text === undefined && !activity.prepare(this, backgroundOnly, focus))
      return false;
  } else if (
    activity?.editing(this, true) ??
    this.matches(":focus,:user-valid,:user-invalid")
  )
    return false;
  if (text === undefined) return { type, native };
  // A stream of appends has no end marker. Never commit a partial number.
  if (type === "number" && !replace) return "NUMBER_REQUIRES_FILL";
  const before = this.value;
  const value = replace
    ? text
    : native
      ? before.slice(0, this.selectionStart) +
        text +
        before.slice(this.selectionEnd)
      : before + text;
  const probe = this.cloneNode(false);
  probe.value = value;
  // Chrome reflects maxlength on all inputs, but only enforces it for text.
  const limited = [
    "text",
    "search",
    "tel",
    "url",
    "email",
    "textarea",
  ].includes(type);
  if (
    probe.value !== value ||
    (limited && this.maxLength >= 0 && value.length > this.maxLength)
  ) {
    if (type === "number") return "INVALID_NUMBER";
    throw new Error("Field cannot accept this value");
  }
  const { x, y, width, height } = this.getBoundingClientRect();
  if (native) {
    if (!activity.insert(this, text, replace, value)) return false;
    return { x, y, width, height };
  }
  // Do not move the user's system caret on a foreground tab.
  const prototype = this.matches("textarea")
    ? HTMLTextAreaElement.prototype
    : HTMLInputElement.prototype;
  const setter = Object.getOwnPropertyDescriptor(prototype, "value").set;
  setter.call(this, value);
  activity?.written.add(this);
  this.dispatchEvent(
    new InputEvent("input", {
      bubbles: true,
      composed: true,
      inputType: "insertText",
      data: text,
    }),
  );
  // Keep the immediate change for fill. Appends commit together on exit.
  const accepted = () =>
    this.isConnected && this.type === type && this.value === value;
  if (replace && before !== value && accepted())
    this.dispatchEvent(new Event("change", { bubbles: true }));
  if (!accepted()) {
    if (type === "number") return "NUMBER_CHANGED";
    throw new Error("Field changed during input");
  }
  if (before !== value) activity?.recordEdit(this, !replace, value);
  return { x, y, width, height };
}

function hitTest(x, y) {
  const hit = this.ownerDocument.elementFromPoint(x, y);
  // Styled radios can draw the circle behind a transparent native input.
  // Recheck the hit and the associated label after any pending blur.
  if (Number(getComputedStyle(this).opacity) === 0) {
    const labeledRadio =
      hit === this &&
      this.matches("input[type=radio]") &&
      Array.from(this.labels).some((label) => {
        const { width, height } = label.getBoundingClientRect();
        return (
          width > 0 &&
          height > 0 &&
          label.checkVisibility({
            visibilityProperty: true,
            opacityProperty: true,
          })
        );
      });
    if (!labeledRadio) return { reason: "not actionable" };
  }
  const blocked =
    !hit || !(this === hit || this.contains(hit) || hit.control === this);
  const disabled =
    !this.isConnected || this.matches(":disabled,[aria-disabled=true]");
  return {
    // Rendering the frame can itself run autofocus. Decide whether to leave
    // the active field in the same document turn as the final target check.
    needsFrame:
      this.ownerDocument.hidden && !this.matches("input,textarea,select"),
    blocker: blocked ? "another element" : null,
    reason: disabled ? "disabled" : null,
  };
}

async function renderedOption(send, objectId, name) {
  // A background tab can suspend the popup's animation at zero opacity.
  // Only advance frames while locating the same option, never replay input.
  for (let frame = 0; ; frame++) {
    const { result, exceptionDetails } = await send("Runtime.callFunctionOn", {
      objectId,
      functionDeclaration: function (name) {
        return globalThis.okouActivity?.resolveOption(this, name);
      }.toString(),
      arguments: [{ value: name }],
    });
    // A regular option outside the current search keeps its original handle.
    if (!exceptionDetails && result.subtype === "null") return;
    if (result.value === "animating" && frame < 4) {
      await renderInputFrame(send);
      continue;
    }
    await send("Runtime.releaseObject", { objectId });
    if (exceptionDetails || result.subtype !== "node")
      throw new Error("Option unavailable");
    return result;
  }
}

function frameTree(frame) {
  return {
    frame: {
      id: frame.id,
      loaderId: frame.loaderId,
      securityOrigin: frame.securityOrigin,
      url: webOrigin(frame.url) ?? "about:blank",
      mimeType: frame.mimeType,
    },
  };
}

function pageNode(node) {
  // No URL properties, arbitrary DOM attributes, input values or frame targets.
  // Even allowed AX values can carry sources and related nodes. Rebuild them.
  const properties = [];
  for (const { name, value } of node.properties ?? []) {
    const state = value.value;
    if (
      (name === "checked" || name === "pressed") &&
      ["true", "false", "mixed"].includes(state)
    )
      properties.push({ name, value: { type: "tristate", value: state } });
    if (
      ["disabled", "expanded", "selected"].includes(name) &&
      typeof state === "boolean"
    )
      properties.push({ name, value: { type: "boolean", value: state } });
  }
  const {
    nodeId,
    backendDOMNodeId,
    parentId,
    childIds,
    role,
    name,
    ignored,
    frameId,
  } = node;
  return {
    nodeId,
    backendDOMNodeId,
    parentId,
    childIds,
    role,
    ignored,
    frameId,
    properties: properties.length ? properties : undefined,
    name: name && {
      type: name.type,
      value: String(name.value ?? "").slice(0, 1500),
    },
  };
}

export function controller(
  tabId,
  current,
  show,
  openBackground,
  capture,
  enterWorld,
) {
  let documentVersion = 0;
  const nodes = new Map();
  const options = new Map();
  const comboboxes = new Map();
  const objects = new Map();
  const worlds = new Map();
  const enterContexts = new Map();
  let frameId;
  let candidate;
  let pressed;
  let editable;
  let body;
  let keyboardTarget;
  let down;
  let pendingClick;
  let chooser;
  let emulating = false;
  let interrupted = false;

  // Keep Chrome's focus through the following form actions. Hiding the
  // renderer between clicks can stall the next compositor frame. The actual
  // active tab is tracked by chrome.tabs, independent of page visibility.
  async function emulateFocus(enabled) {
    if (emulating === enabled || !current()) return;
    emulating = enabled;
    await chrome.debugger.sendCommand(
      { tabId },
      "Emulation.setFocusEmulationEnabled",
      { enabled },
    );
  }
  function takeOver() {
    interrupted = true;
    editable = keyboardTarget = down = chooser = undefined;
    return emulateFocus(false);
  }

  function armFileChooser() {
    chooser = {
      id: crypto.randomUUID(),
      armed: true,
      until: Date.now() + 60000,
    };
    return chooser.id;
  }
  function fileChooser(id) {
    if (chooser && chooser.id === id && chooser.until > Date.now())
      return chooser;
  }

  function confirmClick(id) {
    if (pendingClick && pendingClick.id === id) pendingClick.resolve(true);
  }

  async function nativeClick(send, clickId, { x, y }, ticket) {
    if (pendingClick) throw new ActionError("CLICK_BLOCKED");
    const coords = { x, y, button: "left", clickCount: 1 };
    // The source document can be gone by the time mouseReleased resolves.
    // Only the trusted click on this target can acknowledge the press.
    const { promise, resolve } = Promise.withResolvers();
    const opened = ticket && Promise.withResolvers();
    pendingClick = { id: clickId, resolve, chooser: ticket, opened };
    let timer;
    let dispatched = false;
    try {
      if (ticket) {
        await send("Page.setInterceptFileChooserDialog", { enabled: true });
        if (interrupted || ticket !== chooser)
          throw new Error("Tab changed before press");
      }
      dispatched = true;
      await send("Input.dispatchMouseEvent", {
        ...coords,
        type: "mousePressed",
        buttons: 1,
      });
      if (interrupted || (ticket && ticket !== chooser))
        throw new Error("Tab changed during press");
      await send("Input.dispatchMouseEvent", {
        ...coords,
        type: "mouseReleased",
        buttons: 0,
      });
      // Chrome can report the chooser after acknowledging mouseReleased.
      timer = setTimeout(() => {
        resolve(false);
        opened?.resolve();
      }, 1000);
      if (!(await promise) || !current() || interrupted)
        throw new Error("Click not observed");
      if (opened) await opened.promise;
    } catch {
      // Dispatch itself may fail after the page handled the press.
      throw new ActionError(dispatched ? "CLICK_UNCONFIRMED" : "CLICK_BLOCKED");
    } finally {
      clearTimeout(timer);
      try {
        // A navigation invalidates send(), but the same debugger still needs cleanup.
        if (ticket && current())
          await chrome.debugger.sendCommand(
            { tabId },
            "Page.setInterceptFileChooserDialog",
            { enabled: false },
          );
      } finally {
        pendingClick = undefined;
      }
    }
  }

  // Share the isolated activity tracker with element.fill. Use only the
  // extension context reported by Chrome for the snapshot's frame.
  function observe(method, params, sessionId) {
    if (method === "Page.fileChooserOpened" && pendingClick?.chooser) {
      const ticket = pendingClick.chooser;
      // A second event, a different frame or a missing node is ambiguous.
      ticket.node =
        ticket.node === undefined && !sessionId && params.frameId === frameId
          ? (params.backendNodeId ?? null)
          : null;
      pendingClick.opened.resolve();
    }
    // A new top document gets a fresh isolated tracker. Activation still
    // permanently revokes the binding's new-tab-only privileges in the worker.
    if (!sessionId && method === "Runtime.executionContextsCleared")
      interrupted = false;
    if (method === "Runtime.executionContextCreated") {
      const { id, origin, name, auxData } = params.context;
      if (auxData?.type !== "isolated" || !auxData.frameId) return;
      if (name && name === enterWorld?.())
        enterContexts.set(auxData.frameId, id);
      else if (origin === `chrome-extension://${chrome.runtime.id}`)
        worlds.set(auxData.frameId, id);
    }
    for (const contexts of [worlds, enterContexts]) {
      if (method === "Runtime.executionContextsCleared") contexts.clear();
      if (method === "Runtime.executionContextDestroyed") {
        for (const [frame, id] of contexts)
          if (id === params.executionContextId) contexts.delete(frame);
      }
    }
  }

  // One filtered AX tree or screenshot can occupy this binding at a time.
  let snapshot;
  function clearSnapshot() {
    if (snapshot) clearTimeout(snapshot.timer);
    snapshot = undefined;
  }
  function readSnapshotChunk({ snapshotId, offset } = {}) {
    if (!current() || !snapshot || snapshot.id !== snapshotId)
      return { error: "SNAPSHOT_EXPIRED" };
    if (snapshot.offset !== offset) return { error: "SNAPSHOT_INVALID" };
    const { bytes } = snapshot;
    const block = bytes.subarray(offset, offset + 384 * 1024);
    snapshot.offset += block.length;
    const done = snapshot.offset === bytes.length;
    if (done) clearSnapshot();
    return {
      snapshotId,
      offset,
      total: bytes.length,
      chunk: bytesToBase64(block),
      done,
    };
  }
  function startSnapshot(result) {
    const bytes = new TextEncoder().encode(JSON.stringify(result));
    if (bytes.length > 16 * 1024 * 1024) return { error: "SNAPSHOT_TOO_LARGE" };
    const id = crypto.randomUUID();
    snapshot = {
      id,
      bytes,
      offset: 0,
      timer: setTimeout(clearSnapshot, 60000),
    };
    return readSnapshotChunk({ snapshotId: id, offset: 0 });
  }

  function resetTargets() {
    nodes.clear();
    options.clear();
    comboboxes.clear();
    objects.clear();
    candidate = pressed = editable = body = keyboardTarget = down = undefined;
  }
  function invalidate(restoreFocus = true) {
    ++documentVersion;
    chooser = undefined;
    clearSnapshot();
    resetTargets();
    if (restoreFocus) return emulateFocus(false);
  }
  async function execute(
    method,
    p = {},
    { backgroundOnly, background = false } = {},
  ) {
    const version = documentVersion;
    function check() {
      if (!current() || version !== documentVersion)
        throw new Error("Tab changed");
    }
    const send = (name, params = {}) => {
      check();
      return chrome.debugger.sendCommand({ tabId }, name, params);
    };
    const call = async (objectId, fn, args = []) => {
      if (!objects.has(objectId)) throw new Error("Unknown element");
      const response = await send("Runtime.callFunctionOn", {
        objectId,
        functionDeclaration: fn.toString(),
        returnByValue: true,
        arguments: args.map((value) => ({ value })),
      });
      check();
      if (response.exceptionDetails) throw new Error("Page rejected input");
      return response;
    };
    const isolated = (id) => objects.get(id)?.isolated === true;
    const confirmedChoice = async (id) => {
      const response = await call(id, function () {
        return globalThis.okouActivity.confirmChoice(this);
      }).catch(() => null);
      return !!response?.result.value;
    };
    const edit = (id, args) => {
      if (interrupted) throw new Error("Tab activated");
      return call(id, field, [
        { isolated: isolated(id), background, backgroundOnly, ...args },
      ]);
    };
    // Let page handlers run before rechecking the next target. A blur can
    // replace a control, move a button, or start navigation.
    const finishEdit = async (id) => {
      if (interrupted) throw new Error("Tab activated");
      if (isolated(id))
        await call(id, function () {
          globalThis.okouActivity?.finishEdit(this);
        });
    };
    const resolve = async (backendNodeId) => {
      if (!nodes.has(backendNodeId)) throw new Error("Unknown element");
      const executionContextId = worlds.get(frameId);
      const { object } = await send("DOM.resolveNode", {
        backendNodeId,
        ...(executionContextId !== undefined && { executionContextId }),
      });
      check();
      const name = options.get(backendNodeId);
      const choice =
        executionContextId !== undefined && name
          ? await renderedOption(send, object.objectId, name)
          : undefined;
      check();
      const { objectId, type, subtype } = choice ?? object;
      if (!objectId) throw new Error("No element");
      objects.set(objectId, {
        backendNodeId,
        isolated: executionContextId !== undefined,
        choice: !!choice,
      });
      return { objectId, type, subtype };
    };
    check();
    const previous = editable;
    editable = undefined;
    if (method !== "Input.dispatchKeyEvent") down = undefined;
    switch (method) {
      case "Page.enable":
      case "Runtime.enable":
      case "DOM.enable":
      case "Accessibility.enable":
        return send(method);
      case "Page.getFrameTree":
        return { frameTree: frameTree((await send(method)).frameTree.frame) };
      case "Accessibility.getFullAXTree": {
        clearSnapshot();
        const result = await send(method);
        check();
        const previousKey = keyboardTarget;
        resetTargets();
        frameId = result.nodes[0]?.frameId;
        const filtered = result.nodes.map(pageNode);
        for (const node of filtered) {
          if (!node.backendDOMNodeId) continue;
          if (
            !node.ignored &&
            node.role?.value === "option" &&
            node.name?.value
          )
            options.set(node.backendDOMNodeId, node.name.value.trim());
          if (!node.ignored && node.role?.value === "combobox") {
            const open = node.properties?.some(
              (p) => p.name === "expanded" && p.value.value === true,
            );
            comboboxes.set(node.backendDOMNodeId, open);
            if (open && previousKey === node.backendDOMNodeId)
              keyboardTarget = previousKey;
          }
          const control = [
            "textbox",
            "searchbox",
            "spinbutton",
            "combobox",
            "listbox",
            "checkbox",
            "switch",
            "radio",
          ].includes(node.role?.value);
          nodes.set(
            node.backendDOMNodeId,
            control && !node.ignored ? node.name?.value : undefined,
          );
        }
        show?.({ kind: "read" });
        return { nodes: filtered };
      }
      case "Page.navigate": {
        if (!webOrigin(p.url)) break;
        await invalidate();
        if (!current()) throw new Error("Tab released");
        const nav = await chrome.debugger.sendCommand({ tabId }, method, {
          url: p.url,
        });
        if (nav.errorText || nav.isDownload)
          throw new Error("Navigation failed");
        const until = Date.now() + 14000;
        while (current() && Date.now() < until) {
          const state = await chrome.tabs.get(tabId);
          if (
            state.status === "complete" &&
            !state.pendingUrl &&
            webOrigin(state.url)
          ) {
            const tree = await chrome.debugger.sendCommand(
              { tabId },
              "Page.getFrameTree",
            );
            if (
              !nav.loaderId ||
              tree.frameTree.frame.loaderId === nav.loaderId
            ) {
              return {
                ...nav,
                committed: frameTree(tree.frameTree.frame).frame,
              };
            }
          }
          await new Promise((resolve) => setTimeout(resolve, 50));
        }
        throw new Error("Unconfirmed navigation");
      }
      case "Page.getLayoutMetrics": {
        const metrics = await send(method);
        check();
        if (candidate?.measure)
          candidate.viewport =
            metrics.visualViewport ?? metrics.cssVisualViewport;
        return metrics;
      }
      case "Page.captureScreenshot": {
        if (
          !capture ||
          (p.format && p.format !== "png") ||
          (p.clip && !p.captureBeyondViewport)
        )
          break;
        clearSnapshot();
        const data = await capture(p.captureBeyondViewport === true, check);
        check();
        return { data };
      }
      case "DOM.getBoxModel":
      case "DOM.getContentQuads":
      case "DOM.scrollIntoViewIfNeeded": {
        if (!nodes.has(p.backendNodeId)) break;
        // Keep agent-browser's snapshot ID, but measure the same rendered
        // element that will be hit-tested and receive the native press.
        const target = objects.get(candidate?.objectId);
        if (target?.choice && target.backendNodeId === p.backendNodeId)
          return send(method, { objectId: candidate.objectId });
        return send(method, { backendNodeId: p.backendNodeId });
      }
      case "DOM.resolveNode":
        return { object: await resolve(p.backendNodeId) };
      case "DOM.describeNode": {
        const node = objects.get(p.objectId);
        if (!node) break;
        // Never forward attributes, field values or nested documents.
        return {
          node: { nodeId: 0, backendNodeId: node.backendNodeId, nodeType: 1 },
        };
      }
      case "DOM.getNodeForLocation": {
        if (
          !candidate?.viewport ||
          !Number.isInteger(p.x) ||
          !Number.isInteger(p.y)
        )
          break;
        // agent-browser adds the rounded viewport origin for this CDP lookup.
        // elementFromPoint and the subsequent mouse events use viewport pixels.
        const { objectId, viewport } = candidate;
        // Rust rounds negative half pixels away from zero on RTL pages.
        const origin = (n) => Math.sign(n) * Math.round(Math.abs(n));
        const coords = [
          p.x - origin(viewport.pageX),
          p.y - origin(viewport.pageY),
        ];
        const hit = (await call(objectId, hitTest, coords)).result.value;
        candidate = undefined;
        if (hit.blocker || hit.reason) break;
        candidate = { objectId, coords, needsFrame: hit.needsFrame };
        return { backendNodeId: objects.get(objectId).backendNodeId, frameId };
      }
      case "Runtime.releaseObject":
        if (body && body === p.objectId) {
          body = undefined;
          return {};
        }
        if (!objects.delete(p.objectId)) break;
        return send(method, { objectId: p.objectId });
      case "Runtime.evaluate": {
        if (p.returnByValue !== true) {
          const label = findByName(p.expression, nodes, options);
          if (label !== undefined) return { result: await resolve(label) };
        }
        const text = normalize(p.expression);
        if (
          text.startsWith("(() => { const domToString =") &&
          text.endsWith(`return call(document, 'querySelector', "body"); })()`)
        ) {
          body = crypto.randomUUID();
          return {
            result: { objectId: body, type: "object", subtype: "node" },
          };
        }
        if (text === "1") return scalar(1);
        if (text === "location.href")
          return scalar(
            webOrigin((await chrome.tabs.get(tabId)).url) ?? "about:blank",
          );
        if (text === "document.title")
          return scalar((await chrome.tabs.get(tabId)).title ?? "");
        if (text === "document.readyState")
          return send(method, {
            expression: "document.readyState",
            returnByValue: true,
          });
        // agent-browser's optional cursor scan is outside the AX snapshot.
        if (text.startsWith("(function() { var results = [];"))
          return { result: { type: "object", value: [] } };
        break;
      }
      case "Runtime.callFunctionOn": {
        const op = operation(p.functionDeclaration);
        const id = p.objectId;
        if (body && id === body && op === "text") {
          show?.({ kind: "read" });
          const contextId = worlds.get(frameId);
          if (contextId === undefined) break;
          const response = await send("Runtime.evaluate", {
            contextId,
            expression: "document.body.innerText.slice(0, 16000)",
            returnByValue: true,
          });
          check();
          if (typeof response.result?.value !== "string") break;
          return scalar(response.result.value);
        }
        const object = objects.get(id);
        if (!object) break;
        if (op === "value" && isolated(id)) return call(id, controlValue);
        if (op === "connected")
          return call(id, function () {
            return this.isConnected;
          });
        if (op === "text")
          return call(id, function () {
            if (this.matches("input,textarea,select,script,style")) return "";
            return this.innerText || "";
          });
        if (op === "toggle")
          return call(id, function () {
            return (
              this.isConnected &&
              this.matches("input[type=checkbox],input[type=radio]")
            );
          });
        if (op === "probe" || op === "checked") {
          const result = await call(id, probe);
          const { checked } = result.result.value;
          if (op === "checked") {
            if (checked === null) break;
            return scalar(checked);
          }
          // A type command probes the selection between focus and insertion.
          if (previous?.id === id && !previous.until) editable = previous;
          object.probedChecked = checked;
          return result;
        }
        if (op === "box") {
          // Only check/uncheck binds the probed box. Ordinary clicks have
          // no desired state and must not inherit a previous state query.
          const from = object.probedChecked;
          if (typeof from !== "boolean") break;
          object.toggle = { from, to: !from };
        }
        if (op === "control" || op === "box")
          return { result: { objectId: id, type: "object", subtype: "node" } };
        if (["precheck", "land", "focus", "select", "point"].includes(op))
          keyboardTarget = undefined;
        if (op === "precheck") {
          if (!(await edit(id, { focus: false })).result.value) break;
          return scalar({ ok: true });
        }
        if (op === "land" || op === "focus") {
          await finishEdit(id);
          const control = (await edit(id, { focus: true })).result.value;
          if (!control) {
            show?.({ kind: "skip" });
            break;
          }
          if (interrupted) break;
          keyboardTarget = objects.get(id).backendNodeId;
          editable = {
            id,
            replace: false,
            background,
            native: control.native,
            expectedType: control.type,
          };
          return op === "land" ? scalar({ landed: true }) : scalar(true);
        }
        if (op === "clear" && previous?.id === id && !previous.until) {
          editable = { ...previous, replace: true };
          return { result: { type: "undefined" } };
        }
        if (op === "select") {
          const values = list(p.arguments?.[0]?.value, 64);
          values.forEach((value) => text(value, 16000));
          const by = p.arguments?.[1]?.value;
          if (![null, "value", "label"].includes(by)) break;
          await finishEdit(id);
          if (interrupted) break;
          const result = await call(id, choose, [isolated(id), values, by]);
          keyboardTarget = objects.get(id).backendNodeId;
          return result;
        }
        if (op === "point") {
          candidate = pressed = undefined;
          const result = await call(id, point);
          const { connected, reason } = result.result.value;
          if (connected && !reason) candidate = { objectId: id, measure: true };
          return result;
        }
        break;
      }
      case "Input.insertText": {
        if (!previous || typeof p.text !== "string") break;
        keyboardTarget = undefined;
        const { id, replace, until } = previous;
        const single = /^.$/su.test(p.text);
        if (until && (!single || Date.now() > until)) break;
        if (previous.background !== background || interrupted) break;
        let rect;
        try {
          if (previous.native) await emulateFocus(true);
          rect = (
            await edit(id, {
              text: p.text,
              replace,
              expectedType: previous.expectedType,
            })
          ).result.value;
        } finally {
          if (!rect || typeof rect === "string") await emulateFocus(false);
        }
        if (interrupted) break;
        if (
          ["NUMBER_REQUIRES_FILL", "INVALID_NUMBER", "NUMBER_CHANGED"].includes(
            rect,
          )
        )
          throw new ActionError(rect);
        if (!rect) {
          show?.({ kind: "skip" });
          break;
        }
        // agent-browser type sends one Unicode character per insert, without
        // an end marker. Only consecutive appends can reuse the same node.
        keyboardTarget = objects.get(id).backendNodeId;
        if (!replace && single)
          editable = { ...previous, until: Date.now() + 5000 };
        show?.({
          kind: "type",
          x: rect.x + rect.width / 2,
          y: rect.y + rect.height / 2,
          rect,
        });
        return {};
      }
      case "Input.dispatchKeyEvent": {
        // Do not send a key to the system caret. The down/up pair is bound
        // to one verified node and dispatched only after both halves match.
        const key = p.key;
        const pending = down;
        down = undefined;
        if (
          !keyboardTarget ||
          p.modifiers ||
          ![
            "Enter",
            "Escape",
            "ArrowDown",
            "ArrowUp",
            "ArrowLeft",
            "ArrowRight",
            " ",
          ].includes(key)
        )
          break;
        if (p.type === "keyDown" || p.type === "rawKeyDown") {
          down = { key, id: keyboardTarget };
          return {};
        }
        if (
          p.type !== "keyUp" ||
          pending?.key !== key ||
          pending.id !== keyboardTarget
        )
          break;
        const { objectId } = await resolve(pending.id);
        if (interrupted) break;
        if (
          comboboxes.has(pending.id) &&
          choiceKeys.has(key) &&
          isolated(objectId)
        ) {
          const ready = await call(
            objectId,
            function (key, expanded) {
              if (!this.matches('input[role="combobox"][aria-expanded="true"]'))
                return expanded ? false : null;
              return globalThis.okouActivity.prepareChoiceKey(this, key);
            },
            [key, comboboxes.get(pending.id)],
          );
          if (ready.result.value === false || interrupted) break;
          if (ready.result.value) {
            // Only target the verified search input. Do not include text,
            // modifiers or commands that could trigger implicit submission.
            if (key === "Enter") keyboardTarget = undefined;
            const params = {
              key,
              code: key,
              windowsVirtualKeyCode: choiceKeys.get(key),
            };
            try {
              await send("Input.dispatchKeyEvent", {
                ...params,
                type: "rawKeyDown",
              });
              const stillFocused = await call(objectId, function () {
                return document.activeElement === this && !this.form;
              });
              if (!stillFocused.result.value || interrupted)
                throw new Error("Focus changed");
              await send("Input.dispatchKeyEvent", {
                ...params,
                type: "keyUp",
              });
              if (
                interrupted ||
                (key === "Enter" && !(await confirmedChoice(objectId)))
              )
                throw new Error("Option not selected");
              return {};
            } catch (error) {
              keyboardTarget = undefined;
              if (key === "Enter") throw new ActionError("ENTER_UNCONFIRMED");
              throw error;
            }
          }
        }
        if (key === "Enter" && emulating) {
          // The early Enter guard operates only in a genuinely hidden tab.
          if (!isolated(objectId)) break;
          try {
            await call(objectId, function () {
              globalThis.okouActivity.finishEdit();
            });
          } finally {
            await emulateFocus(false);
          }
          if (interrupted) break;
        }
        const context = enterContexts.get(frameId);
        const eligible = () =>
          !!enterWorld?.() &&
          context !== undefined &&
          enterContexts.get(frameId) === context &&
          keyboardTarget === pending.id;
        const outcome = await call(objectId, documentAction, [
          "driver.key",
          { key, isolated: isolated(objectId), formEnter: eligible() },
        ]);
        if (outcome.result.value?.nativeEnter)
          return pressEnter(tabId, send, pending.id, context, eligible);
        if (outcome.result.value?.skipped === "form-enter")
          throw new ActionError("FORM_ENTER_UNSUPPORTED");
        if (outcome.result.value?.dispatched) return {};
        break;
      }
      case "Input.dispatchMouseEvent": {
        if (
          !candidate?.coords ||
          candidate.coords[0] !== p.x ||
          candidate.coords[1] !== p.y
        )
          break;
        if (p.type === "mouseMoved") return {};
        if (p.button !== "left" || p.clickCount !== 1) break;
        if (p.type === "mousePressed") {
          // Hold the pair until release. A user activation between the two
          // commands must cancel the entire press before any page event.
          const target = candidate;
          if (chooser?.armed && chooser.until > Date.now()) {
            chooser.armed = false;
            target.chooser = chooser;
          } else chooser = undefined;
          pressed = target;
          return {};
        }
        if (p.type !== "mouseReleased" || pressed !== candidate) break;
        const target = candidate;
        candidate = pressed = undefined;
        const object = objects.get(target.objectId);
        if (interrupted || !object) throw new ActionError("CLICK_BLOCKED");
        try {
          if (!object.choice) await finishEdit(target.objectId);
        } catch {
          throw new ActionError("CLICK_BLOCKED");
        }
        if (target.needsFrame) await renderInputFrame(send);
        if (interrupted) throw new ActionError("CLICK_BLOCKED");
        const hit = (await call(target.objectId, hitTest, target.coords)).result
          .value;
        if (hit.blocker || hit.reason) throw new ActionError("CLICK_BLOCKED");
        const { backendNodeId: nodeId, toggle, choice } = object;
        const ticket = target.chooser;
        const context = worlds.get(frameId);
        if (
          ticket &&
          (!context || ticket !== chooser || !object.isolated || toggle)
        )
          throw new ActionError("CLICK_BLOCKED");
        delete object.toggle;
        if (toggle) {
          const state = (await call(target.objectId, probe)).result.value;
          if (state.disabled || state.checked !== toggle.from)
            throw new ActionError("CLICK_BLOCKED");
        }
        show?.({ kind: "click", x: p.x, y: p.y });
        const clickId = crypto.randomUUID();
        if (interrupted) throw new ActionError("CLICK_BLOCKED");
        const outcome = (
          await call(target.objectId, documentAction, [
            "driver.click",
            {
              x: p.x,
              y: p.y,
              backgroundOnly,
              isolated: isolated(target.objectId),
              fileChooser: !!ticket,
              choice,
              clickId,
            },
          ])
        ).result.value;
        if (outcome?.backgroundUrl) {
          if (toggle || interrupted) throw new ActionError("CLICK_BLOCKED");
          await openBackground(outcome.backgroundUrl, check);
          return {};
        }
        if (outcome?.skipped || (outcome?.native && interrupted))
          throw new ActionError("CLICK_BLOCKED");
        if (!outcome?.dispatched && !outcome?.native) break;
        if (outcome.native) {
          await nativeClick(send, clickId, p, ticket);
          if (choice && !(await confirmedChoice(target.objectId)))
            throw new ActionError("CLICK_UNCONFIRMED");
          // Only a confirmed press can account for page-directed focus. A
          // navigation may already have discarded this isolated document.
          if (outcome.trackFocus && !interrupted && version === documentVersion)
            await call(
              target.objectId,
              function (id) {
                globalThis.okouActivity?.finishClick(id);
              },
              [clickId],
            ).catch(() => null);
          if (ticket?.node && ticket === chooser)
            ticket.input = await chosenInput(send, ticket.node, context);
        }
        if (toggle) {
          // Both virtual and trusted clicks can be cancelled or replace the
          // control. Verify the requested state without replaying the press.
          const after = await call(target.objectId, probe).catch(() => null);
          if (after?.result.value.checked !== toggle.to)
            throw new ActionError("CHECK_UNCONFIRMED");
        }
        if (version === documentVersion) keyboardTarget = nodeId;
        return {};
      }
    }
    throw new Error("Unsupported action or expired element");
  }
  return {
    invalidate,
    takeOver,
    observe,
    execute,
    armFileChooser,
    fileChooser,
    cancelFileChooser() {
      chooser = undefined;
    },
    confirmClick,
    startSnapshot,
    readSnapshotChunk,
  };
}
