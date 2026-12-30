import { StrictMode } from "react";
import type { Store } from "ccstate";
import { StoreProvider, useGet, useSet } from "ccstate-react";
import { ViewLifetime } from "@okouai/ui/components/ui/view-lifetime";
import { SharedTooltipProvider } from "@okouai/ui";
import { Toaster } from "@okouai/ui/components/ui/sonner";
import { ErrorBoundary } from "./error-boundary.tsx";
import { BillingFeedbackSurvey } from "./okou-page/components/billing-feedback-survey.tsx";
import { Router } from "./router.tsx";
import { ClerkOptionsProvider } from "./clerk-options-provider.tsx";
import { AuthorizationWindowDialog } from "./components/authorization-window-dialog.tsx";
import { FeatureGuideDialog } from "./components/feature-guide-dialog.tsx";
import type { BootstrapView } from "../signals/bootstrap.ts";
import { AuthV1LoadError } from "./auth-v1/auth-v1-load-error.tsx";
import { StartupError } from "./startup-feedback.tsx";
import { closeLightboxImmediately$ } from "../signals/okou-page/attachment-chips.ts";
import { installChatListBindings$ } from "../signals/chat-page/chat-list-bindings.ts";
import { createChatKeyboardScrollRoot } from "../signals/chat-page/chat-keyboard.ts";
import { createSidebarChatThreadLayoutRef } from "../signals/chat-page/chat-list-layout.ts";
import { createChatListNavigation } from "../signals/chat-page/chat-list-navigation.ts";
import { createSidebarChatThreadItemSignalsRegistry } from "../signals/chat-page/sidebar-chat-thread-item.ts";
import { desktopMenuChatList$ } from "../signals/okou-page/global-keyboard-shortcuts.ts";
import { macWorkspaceTitlebar$ } from "../signals/okou-page/nav.ts";
import { pageSignal$ } from "../signals/page-signal.ts";
import {
  installVoiceQuotaPlans$,
  openVoiceQuotaPlans$,
} from "../signals/voice-io/voice-io-stt.ts";
import { rootSignal$ } from "../signals/root-signal.ts";
import { theme$ } from "../signals/theme.ts";
import { handleAppToasterReady$ } from "../signals/bootstrap/toaster-redirects.ts";
import { detach, Reason } from "../signals/utils.ts";
import {
  isStandalonePwa,
  setupKeyboardDismissGesture,
} from "../lib/keyboard-dismiss-gesture.ts";
import { InstatusStatusNotice } from "./components/instatus-status-notice.tsx";
import { setupViewportPinchPrevention } from "../lib/viewport-pinch.ts";
import { IN_VITEST } from "../env.ts";
import "./css/index.css";

function AppToaster() {
  const signal = useGet(rootSignal$);
  const theme = useGet(theme$);
  const handleToasterReady = useSet(handleAppToasterReady$);

  const handleReady = () => {
    detach(handleToasterReady(signal), Reason.DomCallback, "app-toaster-ready");
  };

  return (
    <Toaster
      theme={theme}
      position="top-center"
      visibleToasts={1}
      duration={IN_VITEST ? Infinity : undefined}
      onReady={handleReady}
    />
  );
}

export const setupRouter = (
  store: Store,
  view: BootstrapView,
  render: (children: React.ReactNode) => void,
) => {
  if (view === "error") {
    render(
      <StoreProvider value={store}>
        <StartupError fallback={<AuthV1LoadError />} />
      </StoreProvider>,
    );
    return;
  }

  const signal = store.get(rootSignal$);
  // Bind the chat list once per app shell so its onRef commands stay stable
  // across page changes and retain the root that owns their follow-ups.
  const navigate$ = createChatListNavigation(signal);
  store.set(installChatListBindings$, {
    navigate$,
    keyboardRoot$: createChatKeyboardScrollRoot(navigate$, signal),
    layoutRef$: createSidebarChatThreadLayoutRef(signal),
    items: createSidebarChatThreadItemSignalsRegistry(signal),
    recentItems: createSidebarChatThreadItemSignalsRegistry(signal),
  });
  // A side chat can survive a route change. The recording owns the quota
  // check, but the page visible when it completes owns the plans dialog.
  store.set(installVoiceQuotaPlans$, () => {
    return store.set(openVoiceQuotaPlans$, store.get(pageSignal$));
  });
  const setTitlebar = window.okouDesktop?.setWorkspaceTitlebar;
  if (setTitlebar) {
    const update = () => {
      setTitlebar(store.get(macWorkspaceTitlebar$));
    };
    const stop = store.watch(macWorkspaceTitlebar$, update);
    signal.addEventListener("abort", stop, { once: true });
    update();
  }
  const menu = window.okouDesktop?.applicationMenu;
  if (menu) {
    const update = () => {
      menu.setChatList(store.get(desktopMenuChatList$));
    };
    const stop = store.watch(desktopMenuChatList$, update);
    signal.addEventListener("abort", stop, { once: true });
    update();
  }
  setupViewportPinchPrevention(signal);
  // Pinned previews belong to this shell even if their source page leaves.
  signal.addEventListener(
    "abort",
    () => {
      if (store.get(rootSignal$) === signal) {
        store.set(closeLightboxImmediately$);
      }
    },
    { once: true },
  );
  if (isStandalonePwa()) {
    const cleanupKeyboardDismissGesture = setupKeyboardDismissGesture();
    signal.addEventListener("abort", cleanupKeyboardDismissGesture, {
      once: true,
    });
  }
  render(
    <StrictMode>
      <StoreProvider value={store}>
        <ViewLifetime value={signal}>
          <SharedTooltipProvider>
            <ErrorBoundary>
              <ClerkOptionsProvider>
                <Router />
              </ClerkOptionsProvider>
              <FeatureGuideDialog />
              <AuthorizationWindowDialog />
              <BillingFeedbackSurvey />
              <InstatusStatusNotice />
            </ErrorBoundary>
            <AppToaster />
          </SharedTooltipProvider>
        </ViewLifetime>
      </StoreProvider>
    </StrictMode>,
  );
};
