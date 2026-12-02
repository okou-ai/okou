import { command, computed, state } from "ccstate";
import type { BillingFeedbackKind } from "@okouai/core/billing-feedback";
import { captureBillingFunnelEvent } from "../lib/posthog.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import {
  billingEntryAttribution$,
  recordBillingEntry$,
  type BillingEntryPoint,
  type BillingCheckoutAttribution,
  type BillingCheckoutKind,
} from "./billing-attribution.ts";

interface FeedbackRequest {
  readonly id: string;
  readonly kind: BillingFeedbackKind;
  readonly sessionKey: string | null;
}

const request$ = state<FeedbackRequest | null>(null);
const upgrade$ = state<{
  readonly id: string;
  readonly sessionKey: string | null;
  readonly checkoutStarted: boolean;
  readonly entryPoint: BillingEntryPoint;
} | null>(null);

export const pendingBillingFeedback$ = computed((get) => {
  const request = get(request$);
  return request?.sessionKey === get(authenticatedSessionKey$) ? request : null;
});

export const requestBillingFeedback$ = command(
  ({ get, set }, kind: BillingFeedbackKind) => {
    set(request$, {
      id: crypto.randomUUID(),
      kind,
      sessionKey: get(authenticatedSessionKey$),
    });
  },
);

export const consumeBillingFeedback$ = command(({ get, set }, id: string) => {
  const request = get(pendingBillingFeedback$);
  if (request?.id !== id) {
    return false;
  }
  set(request$, null);
  return true;
});

/** Logical dialog actions own the attempt, independently of React ref replays. */
export const beginBillingUpgrade$ = command(
  ({ get, set }, entryPoint?: BillingEntryPoint) => {
    if (get(upgrade$)) {
      return;
    }
    const attribution = entryPoint
      ? set(recordBillingEntry$, entryPoint)
      : (get(billingEntryAttribution$) ??
        set(recordBillingEntry$, "billing_settings"));
    const id = attribution.billing_attempt_id;
    set(upgrade$, {
      id,
      sessionKey: get(authenticatedSessionKey$),
      checkoutStarted: false,
      entryPoint: attribution.entry_point,
    });
    captureBillingFunnelEvent("billing_upgrade_dialog_opened", {
      ...attribution,
    });
  },
);

export const finishBillingUpgrade$ = command(
  ({ get, set }, dismissed = true) => {
    const attempt = get(upgrade$);
    if (!attempt) {
      return;
    }
    set(upgrade$, null);
    const sameIdentity = attempt.sessionKey === get(authenticatedSessionKey$);
    captureBillingFunnelEvent("billing_upgrade_dialog_closed", {
      billing_attempt_id: attempt.id,
      entry_point: attempt.entryPoint,
      checkout_started: attempt.checkoutStarted,
      close_reason: dismissed ? "dismissed" : "navigation",
    });
    if (
      dismissed &&
      !attempt.checkoutStarted &&
      sameIdentity &&
      !get(pendingBillingFeedback$)
    ) {
      set(request$, {
        id: attempt.id,
        kind: "upgrade_dismissed",
        sessionKey: attempt.sessionKey,
      });
    }
  },
);

export const markBillingCheckoutStarted$ = command(
  (
    { get, set },
    kind: BillingCheckoutKind,
    attribution?: BillingCheckoutAttribution,
  ) => {
    const attempt = get(upgrade$);
    if (attempt) {
      set(upgrade$, { ...attempt, checkoutStarted: true });
    }
    captureBillingFunnelEvent("billing_checkout_started", {
      ...attribution,
      billing_attempt_id: attribution?.billing_attempt_id ?? attempt?.id,
      entry_point: attribution?.entry_point ?? attempt?.entryPoint,
      checkout_kind: kind,
    });
  },
);

export const markBillingPurchaseCompleted$ = command(
  (
    { get, set },
    checkoutKind?: BillingCheckoutKind,
    attribution?: BillingCheckoutAttribution,
  ) => {
    const attempt = get(upgrade$);
    if (attempt) {
      set(upgrade$, { ...attempt, checkoutStarted: true });
    }
    set(request$, null);
    if (checkoutKind) {
      captureBillingFunnelEvent("billing_purchase_completed", {
        ...attribution,
        checkout_kind: checkoutKind,
        billing_attempt_id: attribution?.billing_attempt_id ?? attempt?.id,
        entry_point: attribution?.entry_point ?? attempt?.entryPoint,
      });
    }
  },
);
