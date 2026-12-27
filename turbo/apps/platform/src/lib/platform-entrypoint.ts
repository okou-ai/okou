import "../polyfill.ts";
import "./preview-bypass-cookie-bootstrap.ts";
import { browserUpgradeRequired } from "./browser-support.ts";
import { initSentry } from "./sentry.ts";
import { captureFirstSkeletonPaint, initPostHog } from "./posthog.ts";
import { createRoot } from "react-dom/client";
import { createStore } from "ccstate";
import { bootstrap$, createPageRoutes } from "../signals/bootstrap.ts";
import { captureConnectorOAuth$ } from "../signals/connectors-page/connector-oauth-continuation.ts";
import { captureDiscordApprovalFragment$ } from "../signals/okou-page/discord-oauth-approval.ts";
import { ASSISTANT_NAME } from "../signals/branding.ts";
import { detach, Reason } from "../signals/utils.ts";
import { setupRouter } from "../views/main.tsx";
import { renderUnsupportedBrowserPage } from "../views/unsupported-browser-page.tsx";

// (no-op Platform release marker refreshed for production delivery at 2026-11-06T21:06:45+08:00)

function startApplication(
  rootSignal: AbortSignal,
  store: ReturnType<typeof createStore>,
): void {
  rootSignal.throwIfAborted();

  // Initialize Sentry before bootstrap so errors during startup are captured
  initSentry();
  initPostHog();
  captureFirstSkeletonPaint();

  async function main() {
    await store.set(
      bootstrap$,
      createPageRoutes(rootSignal),
      (view) => {
        setupRouter(store, view, (el) => {
          const rootEl = document.getElementById("root");
          if (!rootEl) {
            throw new Error("can't find root el to load whole app");
          }
          const root = createRoot(rootEl);
          root.render(el);
          rootSignal.addEventListener("abort", () => {
            root.unmount();
          });
        });
      },
      rootSignal,
    );
  }

  detach(main(), Reason.Entrance, "main");
}

export function startPlatformEntrypoint(): void {
  const rootSignal = window._okou?.rootSignal;
  if (!rootSignal) {
    throw new Error("Platform lifecycle was not initialized");
  }
  rootSignal.throwIfAborted();
  const store = createStore();
  store.set(captureConnectorOAuth$);
  store.set(captureDiscordApprovalFragment$, rootSignal);
  window.__appBootstrapModuleReady = performance.now();
  const browserUpgrade = browserUpgradeRequired();
  if (browserUpgrade) {
    const rootElement = document.getElementById("root");
    if (!rootElement) {
      throw new Error("can't find root el to render unsupported browser page");
    }
    renderUnsupportedBrowserPage(
      rootElement,
      ASSISTANT_NAME,
      browserUpgrade,
      rootSignal,
    );
  } else {
    startApplication(rootSignal, store);
  }
}
