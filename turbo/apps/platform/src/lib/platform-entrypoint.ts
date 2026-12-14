import "../polyfill.ts";
import "./preview-bypass-cookie-bootstrap.ts";
import { browserUpgradeRequired } from "./browser-support.ts";
import { initSentry } from "./sentry.ts";
import { captureFirstSkeletonPaint, initPostHog } from "./posthog.ts";
import { createRoot } from "react-dom/client";
import { createStore } from "ccstate";
import { bootstrap$ } from "../signals/bootstrap.ts";
import { captureDiscordApprovalFragment$ } from "../signals/okou-page/discord-oauth-approval.ts";
import { ASSISTANT_NAME } from "../signals/branding.ts";
import { detach, Reason } from "../signals/utils.ts";
import { setupRouter } from "../views/main.tsx";
import { renderUnsupportedBrowserPage } from "../views/unsupported-browser-page.tsx";

import { imePreviewMode } from "./composer-ime-trace.ts";
import {
  loadInitialLocaleResources,
  initializeI18nWithResources,
} from "../i18n/index.ts";
import { hideBootstrapSkeleton } from "../signals/app-skeleton.ts";
import { setRootSignal$ } from "../signals/root-signal.ts";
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
  if (imePreviewMode() === "lab") {
    detach(renderImePreview(rootSignal), Reason.Entrance, "IME preview");
    return;
  }
  const store = createStore();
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

// An isolated comparison with no account, chat history, submission or remote saves.
async function renderImePreview(signal: AbortSignal) {
  const store = createStore();
  store.set(setRootSignal$, signal);
  await initializeI18nWithResources(
    await loadInitialLocaleResources("en-US", signal),
    signal,
  );
  await hideBootstrapSkeleton(signal);
  const element = document.getElementById("root");
  if (!element) {
    throw new Error("Missing preview root");
  }
  const root = createRoot(element);
  setupRouter(store, "ime-preview", (view) => {
    root.render(view);
  });
  signal.addEventListener("abort", () => {
    return root.unmount();
  });
}
