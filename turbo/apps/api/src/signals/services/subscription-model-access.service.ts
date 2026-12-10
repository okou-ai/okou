import type { ModelProviderSubscriptionModelAccess } from "@okouai/db/jsonb-contracts/model-provider-account";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { sql } from "drizzle-orm";
import { array, object, record, string } from "zod";

export const subscriptionModelAccessSchema = object({
  allowedModels: array(string()).optional(),
  deniedModels: array(string()).optional(),
  serviceTiers: record(string(), array(string())).optional(),
});

export interface SubscriptionModelAccessContext {
  readonly type: string;
  readonly planType?: string | null;
  readonly modelAccess?: ModelProviderSubscriptionModelAccess;
}

/** Invalidating usage or credentials must not erase confirmed model permissions. */
export function subscriptionModelAccessOnlyCache() {
  return sql`CASE WHEN ${modelProviderAccounts.subscriptionUsageCache} ? 'modelAccess'
    THEN jsonb_build_object('modelAccess', ${modelProviderAccounts.subscriptionUsageCache}->'modelAccess')
    ELSE NULL END`;
}

function canonicalModel(model: string): string {
  const canonical = model.replace(/\[1m\]$/u, "").replace(/-\d{8}$/u, "");
  return canonical.startsWith("gemini-")
    ? canonical.replace(/-(?:low|medium|high|xhigh)$/u, "")
    : canonical;
}

function matchesModel(candidate: string, model: string, upstreamModel: string) {
  const canonical = canonicalModel(candidate);
  return (
    canonical === canonicalModel(model) ||
    canonical === canonicalModel(upstreamModel)
  );
}

/** Listing only: a plan change does not rewrite or reconcile saved selections. */
export function subscriptionModelVisible(
  subscription: SubscriptionModelAccessContext,
  model: string,
  upstreamModel: string,
): boolean {
  const plan = subscription.planType?.trim().toLowerCase();
  if (
    subscription.type === "codex-oauth-token" &&
    (plan === "free" || plan === "go") &&
    model !== "gpt-6-luna"
  ) {
    return false;
  }
  if (subscription.type === "claude-code-oauth-token" && plan === "free") {
    return false;
  }
  if (
    subscription.type === "antigravity" &&
    (plan === "free" || plan === "plus") &&
    model !== "gemini-4-hydrogen"
  ) {
    return false;
  }
  const access = subscription.modelAccess;
  if (
    access?.deniedModels?.some((candidate) => {
      return matchesModel(candidate, model, upstreamModel);
    })
  ) {
    return false;
  }
  if (access?.allowedModels !== undefined) {
    return access.allowedModels.some((candidate) => {
      return matchesModel(candidate, model, upstreamModel);
    });
  }
  // A Google Pro label cannot distinguish a paid plan from a standard trial.
  // Without an account inventory, only Ultra confirms frontier-model access.
  if (subscription.type === "antigravity" && plan !== "ultra") {
    return model === "gemini-4-hydrogen";
  }
  return true;
}

/** Intersect product route tiers with the current account's upstream tiers. */
export function subscriptionModelServiceTiers(
  subscription: SubscriptionModelAccessContext,
  model: string,
  upstreamModel: string,
  routeTiers: readonly string[],
): readonly string[] {
  if (subscription.type !== "codex-oauth-token") {
    return [];
  }
  const plan = subscription.planType?.trim().toLowerCase();
  if (plan === "free" || plan === "go") {
    return [];
  }
  const accountTiers =
    subscription.modelAccess?.serviceTiers?.[upstreamModel] ??
    subscription.modelAccess?.serviceTiers?.[model];
  return routeTiers.filter((tier) => {
    if (accountTiers !== undefined && !accountTiers.includes(tier)) {
      return false;
    }
    if (tier !== "ultrafast") {
      return true;
    }
    // A generic `pro` claim does not identify Pro 100/200/500; only the
    // authenticated catalog can confirm Ultrafast (including org permissions).
    return accountTiers?.includes("ultrafast") === true;
  });
}
