import { bytesToBase64 } from "./common.js";

// Chrome's debugger is privileged. Reconstruct every request locally. In
// particular, never evaluate script supplied by the agent or the native host.
export function webOrigin(url) {
  if (!URL.canParse(url)) return null;
  const parsed = new URL(url);
  if (
    ["http:", "https:"].includes(parsed.protocol) &&
    !parsed.username &&
    !parsed.password
  ) {
    return parsed.origin;
  }
  return null;
}

const scalar = (value) => ({ result: { type: typeof value, value } });
const normalize = (code) =>
  typeof code === "string" ? code.replace(/\s+/g, " ").trim() : "";

// The browser has only one focused control. Keep agent-browser's focus and
// select steps virtual and commit the edit on the resolved node in one turn.
// No intermediate clear, field contents or keystrokes go to the user's caret.
function field(text, replace) {
  if (
    !this.isConnected ||
    !this.matches("input,textarea") ||
    this.matches(
      "input[type=password],input[type=file],input[autocomplete~=one-time-code],input[autocomplete~=current-password],input[autocomplete~=new-password],:disabled,[readonly]",
    )
  ) {
    throw new Error("Use native input");
  }
  if (this.matches(":focus,:user-valid,:user-invalid")) return false;
  if (text === undefined) return true;
  const { x, y, width, height } = this.getBoundingClientRect();
  const prototype = this.matches("textarea")
    ? HTMLTextAreaElement.prototype
    : HTMLInputElement.prototype;
  const setter = Object.getOwnPropertyDescriptor(prototype, "value").set;
  setter.call(this, replace ? text : this.value + text);
  this.dispatchEvent(
    new InputEvent("input", {
      bubbles: true,
      composed: true,
      inputType: "insertText",
      data: text,
    }),
  );
  return { x, y, width, height };
}

function hitTest(x, y) {
  const hit = this.ownerDocument.elementFromPoint(x, y);
  const blocked =
    !hit || !(this === hit || this.contains(hit) || hit.control === this);
  const disabled =
    !this.isConnected || this.matches(":disabled,[aria-disabled=true]");
  const active = this.ownerDocument.activeElement;
  // Focusing the agent's own target would turn the next fill into an
  // apparent conflict, and can also move a user's insertion point.
  const preserveFocus =
    this.matches("input,textarea,select") ||
    active?.matches("input,textarea,select,iframe") ||
    active?.isContentEditable;
  return {
    preserveFocus,
    blocker: blocked ? "another element" : null,
    reason: disabled ? "disabled" : null,
  };
}

function clickWithoutFocus(x, y) {
  const hit = this.ownerDocument.elementFromPoint(x, y);
  if (
    !this.isConnected ||
    !hit ||
    !(hit === this || this.contains(hit) || hit.control === this) ||
    this.matches(":disabled,[aria-disabled=true]") ||
    typeof this.click !== "function"
  )
    return false;
  // Preserve a live editor. Hidden tabs can also acknowledge Input without delivery.
  // Choose a single strategy up front. Never replay a possibly delivered click.
  let delivered = false;
  const receive = () => {
    delivered = true;
  };
  this.addEventListener("click", receive, { capture: true, once: true });
  try {
    this.click();
    return delivered;
  } finally {
    this.removeEventListener("click", receive, true);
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
    name: name && {
      type: name.type,
      value: String(name.value ?? "").slice(0, 1500),
    },
  };
}

export function controller(tabId, current, show) {
  let documentVersion = 0;
  const nodes = new Set();
  const objects = new Set();
  let candidate;
  let pressed;
  let editable;

  // Only an oversized, already filtered AX tree ever occupies this slot.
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

  function invalidate() {
    ++documentVersion;
    clearSnapshot();
    nodes.clear();
    objects.clear();
    candidate = pressed = editable = undefined;
  }
  async function execute(method, p = {}) {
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
    check();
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
        nodes.clear();
        objects.clear();
        candidate = pressed = editable = undefined;
        for (const node of result.nodes) {
          if (node.backendDOMNodeId) nodes.add(node.backendDOMNodeId);
        }
        show?.({ kind: "read" });
        return { nodes: result.nodes.map(pageNode) };
      }
      case "Page.navigate": {
        if (!webOrigin(p.url)) break;
        invalidate();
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
      case "DOM.getBoxModel":
      case "DOM.scrollIntoViewIfNeeded":
      case "DOM.resolveNode": {
        if (!nodes.has(p.backendNodeId)) break;
        const result = await send(method, { backendNodeId: p.backendNodeId });
        check();
        if (method === "DOM.resolveNode") {
          const { objectId, type, subtype } = result.object;
          if (!objectId) break;
          objects.add(objectId);
          return { object: { objectId, type, subtype } };
        }
        return result;
      }
      case "Runtime.evaluate": {
        const text = normalize(p.expression);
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
        const code = normalize(p.functionDeclaration);
        if (code === "function() { return this.isConnected; }")
          return call(p.objectId, function () {
            return this.isConnected;
          });
        if (
          code ===
          "function() { return this.innerText || this.textContent || ''; }"
        )
          return call(p.objectId, function () {
            if (this.matches("input,textarea,select,script,style")) return "";
            return this.innerText || "";
          });
        if (code === "function() { this.focus(); }") {
          editable = undefined;
          const result = await call(p.objectId, field);
          if (!result.result.value) {
            show?.({ kind: "skip" });
            break;
          }
          editable = { id: p.objectId, replace: false };
          return result;
        }
        if (
          code.startsWith("function() { this.select && this.select();") &&
          editable &&
          editable.id === p.objectId
        ) {
          editable.replace = true;
          return { result: { type: "undefined" } };
        }
        if (
          code.startsWith("function(x, y) { let topDoc = this.ownerDocument")
        ) {
          candidate = pressed = undefined;
          const coords = p.arguments?.map((a) => a.value);
          if (coords?.length !== 2 || !coords.every(Number.isFinite)) break;
          const result = await call(p.objectId, hitTest, coords);
          const { blocker, reason } = result.result.value;
          if (!blocker && !reason) {
            candidate = { objectId: p.objectId, coords };
            show?.({ kind: "move", x: coords[0], y: coords[1] });
          }
          return scalar({ blocker, reason });
        }
        break;
      }
      case "Input.insertText": {
        if (!editable || typeof p.text !== "string") break;
        const { id, replace } = editable;
        editable = undefined;
        const rect = (await call(id, field, [p.text, replace])).result.value;
        if (!rect) {
          show?.({ kind: "skip" });
          break;
        }
        show?.({
          kind: "type",
          x: rect.x + rect.width / 2,
          y: rect.y + rect.height / 2,
          rect,
        });
        return {};
      }
      case "Input.dispatchMouseEvent": {
        if (
          !candidate ||
          candidate.coords[0] !== p.x ||
          candidate.coords[1] !== p.y
        )
          break;
        if (p.type === "mouseMoved") return {};
        if (p.button !== "left" || p.clickCount !== 1) break;
        if (p.type === "mousePressed") {
          pressed = candidate;
          return {};
        }
        if (p.type !== "mouseReleased" || pressed !== candidate) break;
        const target = candidate;
        candidate = pressed = undefined;
        const tab = await chrome.tabs.get(tabId);
        const hit = (await call(target.objectId, hitTest, target.coords)).result
          .value;
        if (hit.blocker || hit.reason) break;
        show?.({ kind: "click", x: p.x, y: p.y });
        if (!tab.active || hit.preserveFocus) {
          const outcome = await call(
            target.objectId,
            clickWithoutFocus,
            target.coords,
          );
          if (!outcome.result.value) throw new Error("Click not confirmed");
          return {};
        }
        const coords = { x: p.x, y: p.y, button: "left", clickCount: 1 };
        await send(method, { ...coords, type: "mousePressed", buttons: 1 });
        return send(method, { ...coords, type: "mouseReleased", buttons: 0 });
      }
    }
    throw new Error("Unsupported action or expired element");
  }
  return { invalidate, execute, startSnapshot, readSnapshotChunk };
}
