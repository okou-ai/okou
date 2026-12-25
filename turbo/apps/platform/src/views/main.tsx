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
import { rootSignal$ } from "../signals/root-signal.ts";
import { pageSignal$ } from "../signals/page-signal.ts";
import {
  installVoiceQuotaPlans$,
  openVoiceQuotaPlans$,
} from "../signals/voice-io/voice-io-stt.ts";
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
        <AuthV1LoadError />
      </StoreProvider>,
    );
    return;
  }

  const signal = store.get(rootSignal$);
  setupViewportPinchPrevention(signal);
  // A side chat can survive a route change. The recording owns the quota
  // check, but the page visible when it completes owns the plans dialog.
  store.set(installVoiceQuotaPlans$, () => {
    return store.set(openVoiceQuotaPlans$, store.get(pageSignal$));
  });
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
