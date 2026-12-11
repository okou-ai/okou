// Self-contained application code embedded in an opaque-origin document.
export const htmlPreviewBridge = String.raw`
// This application-owned module runs only in an opaque-origin preview frame.
// Report authors cannot supply scripts or the per-mount CSP nonce.
const { document, parent } = globalThis;
const script = document.querySelector("script[data-session]");
const session = script.dataset.session;
const targetOrigin = decodeURIComponent(script.dataset.targetOrigin);
let previousHeight = 0;
let initialized = false;
const reportHeight = () => {
  if (!initialized) {
    return;
  }
  const root = document.body.firstElementChild;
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
const decoded = await Promise.allSettled([
  document.fonts?.ready,
  ...Array.from(document.querySelectorAll("img"), (image) => {
    return image.decode();
  }),
]);
if (
  decoded.some((result) => {
    return result.status === "rejected";
  })
) {
  parent.postMessage({ type: "markdown-html-error", session }, targetOrigin);
} else {
  globalThis.requestAnimationFrame(() => {
    initialized = true;
    reportHeight();
  });
}
`;
