import indexHtml from "../../index.html?raw";

type InlineLifecycle = (
  window: Window,
  controller: typeof AbortController,
) => void;

function readForceUpgradeNotice(document: Document): HTMLElement {
  const element = document.getElementById("app-force-upgrade");
  if (!element) {
    throw new Error("index.html is missing #app-force-upgrade");
  }
  return element;
}

const page = new DOMParser().parseFromString(indexHtml, "text/html");
const source = page.querySelector("[data-okou-lifecycle]")?.textContent;
if (!source) {
  throw new Error("index.html is missing the platform lifecycle script");
}
const forceUpgradeNotice = readForceUpgradeNotice(page);
const runLifecycle = new Function(
  "window",
  "AbortController",
  source,
) as InlineLifecycle;

const FORCE_UPGRADE_RELOAD_KEY = "okou:force-upgrade-reload";

export function resetReloadGuards(): void {
  const platformWindow = window;
  platformWindow.sessionStorage.removeItem(FORCE_UPGRADE_RELOAD_KEY);
  platformWindow.sessionStorage.removeItem("okou:session-recovery-reload");
}

/** Runs the deployed HTML script, with document disposal owned by the test. */
export function installPlatformLifecycle(signal: AbortSignal): void {
  signal.throwIfAborted();
  const platformWindow = window;
  const notice = document.importNode(forceUpgradeNotice, true);
  document.body.appendChild(notice);
  class DocumentAbortController extends AbortController {
    constructor() {
      super();
      signal.addEventListener(
        "abort",
        () => {
          this.abort(signal.reason);
        },
        { once: true },
      );
    }
  }
  runLifecycle(platformWindow, DocumentAbortController);
  signal.addEventListener(
    "abort",
    () => {
      notice.remove();
      delete platformWindow._okou;
    },
    { once: true },
  );
}
