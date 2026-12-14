import indexHtml from "../../index.html?raw";

const page = new DOMParser().parseFromString(indexHtml, "text/html");
const source = page.querySelector("[data-okou-google-sdk]")?.textContent;
if (!source) {
  throw new Error("index.html is missing the Google SDK bootstrap");
}
const runBootstrap = new Function(source) as () => void;

const GOOGLE_SCRIPTS =
  'script[src^="https://apis.google.com/"], script[src^="https://accounts.google.com/"]';

/**
 * Runs the deployed Google SDK bootstrap. jsdom never completes Google script
 * requests, so discarding the test document fails the ones still pending, as
 * leaving the page would.
 */
export function installGoogleSdkBootstrap(signal: AbortSignal): void {
  signal.throwIfAborted();
  runBootstrap();
  signal.addEventListener(
    "abort",
    () => {
      for (const script of document.head.querySelectorAll(GOOGLE_SCRIPTS)) {
        script.dispatchEvent(new Event("error"));
      }
      delete window.__okouGoogleSdk;
    },
    { once: true },
  );
}
