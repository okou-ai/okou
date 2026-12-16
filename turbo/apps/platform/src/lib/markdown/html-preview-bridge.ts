export class HtmlPreviewWheelEvent extends Event {
  constructor(
    readonly direction: -1 | 1,
    readonly startedAt: number,
  ) {
    super("okou:html-preview-wheel", { bubbles: true });
  }
}

// Self-contained application code embedded in an opaque-origin document.
export const htmlPreviewBridge = String.raw`
// This application-owned module runs only in an opaque-origin preview frame.
// Report authors cannot supply scripts or the per-mount CSP nonce.
const { document, parent } = globalThis;
const script = document.querySelector("script[data-session]");
const session = script.dataset.session;
const targetOrigin = decodeURIComponent(script.dataset.targetOrigin);
// The browser can scroll the surrounding chat, but wheel events stay in
// this document. Leave scrolling native and timestamp the gesture across documents.
if (script.dataset.surface === "chat") {
  globalThis.addEventListener("wheel", (event) => {
    if (event.isTrusted && !event.defaultPrevented && !event.ctrlKey &&
        Math.abs(event.deltaY) > Math.abs(event.deltaX)) {
      parent.postMessage(
        {
          type: "markdown-html-wheel",
          session,
          direction: Math.sign(event.deltaY),
          startedAt: performance.timeOrigin + event.timeStamp,
        },
        targetOrigin,
      );
    }
  }, { passive: true });
}
let previousHeight = 0;
let initialized = false;
const root = document.body.firstElementChild;
const reportHeight = () => {
  if (!initialized) {
    return;
  }
  const height = Math.max(
    1,
    Math.ceil(Math.max(root.getBoundingClientRect().height, root.scrollHeight)),
  );
  if (height > 0 && height !== previousHeight) {
    previousHeight = height;
    parent.postMessage(
      { type: "markdown-html-height", session, height },
      targetOrigin,
    );
  }
};
globalThis.addEventListener("load", reportHeight);
globalThis.addEventListener("resize", reportHeight);
document.addEventListener("load", reportHeight, true);
document.addEventListener("toggle", reportHeight, true);
let revision = 0;
let streaming = script.dataset.streaming === "true";
const measure = async () => {
  const current = ++revision;
  initialized = false;
  const decoded = await Promise.allSettled([
    document.fonts?.ready,
    ...Array.from(root.querySelectorAll("img"), (image) => image.decode()),
  ]);
  if (current !== revision) return;
  if (!streaming && decoded.some((result) => result.status === "rejected")) {
    parent.postMessage({ type: "markdown-html-error", session }, targetOrigin);
    return;
  }
  // Offscreen sandbox frames can suspend animation frames until scrolled
  // into view. The layout read is synchronous once fonts and images are ready.
  initialized = true;
  reportHeight();
};

// Follow the growing right edge of a streamed document. Keep unchanged nodes
// and native disclosure state; replace a subtree when its element changes.
const reconcile = (node, next) => {
  if (node.isEqualNode(next)) return;
  if (node.nodeType === 3 && next.nodeType === 3) {
    node.data = next.data;
    return;
  }
  if (node.nodeType !== 1 || next.nodeType !== 1 ||
      node.namespaceURI !== next.namespaceURI || node.localName !== next.localName ||
      (node.localName !== "details" && !node.cloneNode(false).isEqualNode(next.cloneNode(false)))) {
    node.replaceWith(document.importNode(next, true));
    return;
  }
  const children = next.childNodes;
  for (let i = 0; i < children.length; i++) {
    const old = node.childNodes[i];
    if (old) reconcile(old, children[i]);
    else node.appendChild(document.importNode(children[i], true));
  }
  while (node.childNodes.length > children.length) node.lastChild.remove();
};
if (streaming) {
  // Only the authenticated parent receives this capability. Do not accept
  // arbitrary window messages in an opaque-origin sandbox.
  document.documentElement.style.overflowY = "hidden";
  const channel = new MessageChannel();
  channel.port1.onmessage = ({ data }) => {
    try {
      const next = new DOMParser().parseFromString(data.html, "text/html");
      const style = document.head.querySelector("style");
      const css = next.head.querySelector("style").textContent;
      if (style.textContent !== css) style.textContent = css;
      reconcile(root, next.body.firstElementChild);
      streaming = data.streaming;
      document.documentElement.style.overflowY = streaming ? "hidden" : "";
      previousHeight = 0;
      measure();
    } catch {
      parent.postMessage({ type: "markdown-html-error", session }, targetOrigin);
    }
  };
  parent.postMessage({ type: "markdown-html-port", session }, targetOrigin, [channel.port2]);
}
await measure();
`;
