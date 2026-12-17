import { command, computed, state } from "ccstate";
import { enum as enum_, object, uuid, type infer as Infer } from "zod";
import { captureBillingFunnelEvent } from "../lib/posthog.ts";
import { authenticatedSessionKey$ } from "./auth.ts";

const entryPointSchema = enum_([
  "sidebar_upgrade",
  "audit_upgrade",
  "pwa_me_upgrade",
  "queue_upgrade",
  "computer_limit",
  "billing_settings",
  "workspace_security",
  "credit_balance",
  "chat_insufficient_credits",
  "chat_upgrade_card",
  "artifact_download",
  "artifact_export",
  "hosted_site_url",
  "hosted_site_banner",
  "hosted_site_domain",
  "model_selection",
  "presentation_slide_count",
  "presentation_prompt_limit",
  "voice_quota",
  "workflow_webhook",
  "member_invitation",
  "member_packages",
  "billing_credits",
  "chat_credits",
  "sidebar_credits",
  "pwa_me_credits",
  "billing_concurrency",
  "queue_concurrency",
  "billing_deep_link",
  "billing_auto_recharge",
  "billing_portal",
]);

export type BillingEntryPoint = Infer<typeof entryPointSchema>;

export type BillingUpgradeEntry =
  | BillingEntryPoint
  | {
      readonly entryPoint: "presentation_slide_count";
      readonly slideCount: string;
    };

const checkoutSchema = object({
  billing_attempt_id: uuid(),
  entry_point: entryPointSchema,
  checkout_kind: enum_([
    "plan",
    "usage_pack",
    "credits",
    "concurrency",
    "member_invitation",
    "usage_pack_change",
    "usage_pack_migration",
    "concurrency_change",
    "plan_restore",
    "auto_recharge",
    "portal",
  ]),
  target_tier: enum_(["pro", "team"]).optional(),
  plan_version: enum_(["legacy", "usage_pack"]).optional(),
});

export type BillingCheckoutAttribution = Infer<typeof checkoutSchema>;
export type BillingCheckoutKind = BillingCheckoutAttribution["checkout_kind"];

const entry$ = state<{
  readonly billing_attempt_id: string;
  readonly entry_point: BillingEntryPoint;
  readonly sessionKey: string | null;
} | null>(null);

export const billingEntryAttribution$ = computed((get) => {
  const entry = get(entry$);
  if (!entry || entry.sessionKey !== get(authenticatedSessionKey$)) {
    return null;
  }
  return {
    billing_attempt_id: entry.billing_attempt_id,
    entry_point: entry.entry_point,
  };
});

export const recordBillingEntry$ = command(
  ({ get, set }, entryPoint: BillingEntryPoint) => {
    const attribution = {
      billing_attempt_id: crypto.randomUUID(),
      entry_point: entryPoint,
    };
    set(entry$, {
      ...attribution,
      sessionKey: get(authenticatedSessionKey$),
    });
    captureBillingFunnelEvent("billing_entry_clicked", attribution);
    return attribution;
  },
);

export const clearBillingEntry$ = command(
  ({ get, set }, attemptId?: string) => {
    if (!attemptId || get(entry$)?.billing_attempt_id === attemptId) {
      set(entry$, null);
    }
  },
);

export const billingCheckoutAttribution$ = command(
  (
    { get },
    kind: BillingCheckoutKind,
    targetTier?: "pro" | "team",
  ): BillingCheckoutAttribution => {
    const entry = get(billingEntryAttribution$);
    if (!entry) {
      throw new Error("Billing checkout has no entry attribution");
    }
    return {
      ...entry,
      checkout_kind: kind,
      ...(kind === "plan"
        ? { plan_version: "legacy" as const }
        : kind === "usage_pack"
          ? { plan_version: "usage_pack" as const }
          : {}),
      ...(targetTier ? { target_tier: targetTier } : {}),
    };
  },
);

const RETURN_PARAMS = {
  billing_attempt_id: "billing_attempt_id",
  entry_point: "billing_entry_point",
  checkout_kind: "billing_checkout_kind",
  target_tier: "billing_target_tier",
  plan_version: "billing_plan_version",
} as const;

/** Carry this purchase's snapshot across Stripe redirects and new tabs. */
export function attributeBillingReturnUrl(
  url: URL,
  attribution: BillingCheckoutAttribution,
): URL {
  for (const [property, param] of Object.entries(RETURN_PARAMS)) {
    const value = attribution[property as keyof typeof RETURN_PARAMS];
    if (value) {
      url.searchParams.set(param, value);
    } else {
      url.searchParams.delete(param);
    }
  }
  return url;
}

export function readBillingReturnAttribution(
  params: URLSearchParams,
): BillingCheckoutAttribution | undefined {
  const result = checkoutSchema.safeParse({
    billing_attempt_id: params.get(RETURN_PARAMS.billing_attempt_id),
    entry_point: params.get(RETURN_PARAMS.entry_point),
    checkout_kind: params.get(RETURN_PARAMS.checkout_kind),
    target_tier: params.get(RETURN_PARAMS.target_tier) ?? undefined,
    plan_version: params.get(RETURN_PARAMS.plan_version) ?? undefined,
  });
  return result.success ? result.data : undefined;
}

export function clearBillingReturnAttribution(params: URLSearchParams): void {
  for (const param of Object.values(RETURN_PARAMS)) {
    params.delete(param);
  }
}
