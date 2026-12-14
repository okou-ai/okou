import type { BillingCheckoutAttribution } from "../billing-attribution.ts";
// Paid-onboarding product analytics. Attribution and advertising delivery happen on the website.
import { command } from "ccstate";
import { capturePaidOnboardingEvent } from "../../lib/posthog.ts";
import { sendAcquisitionEvent$ } from "../acquisition/events.ts";

type TelemetryProperties = Record<string, string | number | boolean>;

function telemetryProperties(): TelemetryProperties {
  return {
    flow: "paid_onboarding",
    route_path: window.location.pathname,
  };
}

/**
 * The prompt handoff is the one onboarding step this funnel still sees. It
 * keeps the `make` key the step has always reported under.
 */
export const capturePaidOnboardingStepViewed$ = command((): void => {
  capturePaidOnboardingEvent("StepViewed", {
    ...telemetryProperties(),
    step_key: "make",
    step_index: 0,
    step_count: 1,
  });
});

export const capturePaidOnboardingCheckoutCreated$ = command(
  (
    _context,
    checkoutSource: string,
    attribution?: BillingCheckoutAttribution,
  ): void => {
    capturePaidOnboardingEvent("CheckoutCreated", {
      ...telemetryProperties(),
      checkout_source: checkoutSource,
      ...attribution,
    });
  },
);

export const capturePaidOnboardingRedirectToStripe$ = command(
  (
    { set },
    checkoutSource: "paywall",
    attribution?: BillingCheckoutAttribution,
  ): void => {
    set(sendAcquisitionEvent$, "checkout-start");
    capturePaidOnboardingEvent("RedirectToStripe", {
      ...telemetryProperties(),
      checkout_source: checkoutSource,
      ...attribution,
    });
  },
);
