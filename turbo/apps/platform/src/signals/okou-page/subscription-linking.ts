import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";
import { captureSubscriptionLinkingEvent } from "../../lib/posthog.ts";
import { limitingSubscriptionUsageWindow } from "../../lib/subscription-usage-windows.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { thirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { openSettingsDialogAt$ } from "./settings/settings-dialog.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "./settings/claude-code-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "./settings/codex-device-auth.ts";

export type SubscriptionLinkingSource =
  "composer_model_slot" | "composer_model_panel" | "account_menu" | "me_page";

/** Subscriptions every linking entry offers; Antigravity is a staff pilot. */
export type LinkableSubscriptionProvider = Exclude<
  PersonalSubscriptionProviderType,
  "antigravity"
>;

/** Both subscriptions, in the order every entry lists them. */
export const SUBSCRIPTION_PROVIDERS: readonly LinkableSubscriptionProvider[] = [
  "codex-oauth-token",
  "claude-code-oauth-token",
];

/** All personal subscriptions shown in composer model groups and quota headers. */
export const PERSONAL_SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  [...SUBSCRIPTION_PROVIDERS, "antigravity"];

interface SubscriptionPlanUsage {
  readonly type: PersonalSubscriptionProviderType;
  /** The tighter usage window of the active account, when it is reported. */
  readonly remainingPercent: number | null;
  /** Which window `remainingPercent` belongs to, so the caption can name it. */
  readonly limitingWindow: "fiveHour" | "week" | null;
}

export const subscriptionLinkingEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[
    FeatureSwitchKey.SubscriptionLinkingEntry
  ];
});

export const subscriptionLinkingUnlinked$ = computed(async (get) => {
  if (!(await get(subscriptionLinkingEnabled$))) {
    return null;
  }
  const { subscriptions } = await get(thirdPartySubscriptions$);
  return subscriptions.length === 0;
});

/** Usage is read only by the model panel's quota leaves, never its structure. */
export const subscriptionPlanUsage$ = computed(async (get) => {
  const { subscriptions } = await get(thirdPartySubscriptions$);
  return PERSONAL_SUBSCRIPTION_PROVIDERS.map((type): SubscriptionPlanUsage => {
    const active = subscriptions.find((account) => {
      return account.type === type && account.isActive !== false;
    });
    const limiting = limitingSubscriptionUsageWindow(active?.subscriptionUsage);
    const remainingPercent = limiting?.remainingPercent ?? null;
    return {
      type,
      remainingPercent,
      limitingWindow:
        limiting !== null && remainingPercent !== null ? limiting.kind : null,
    };
  });
});

export const trackSubscriptionLinkingOpened$ = command(
  (_, source: SubscriptionLinkingSource) => {
    captureSubscriptionLinkingEvent("entry_clicked", source);
  },
);

/** Every entry names the provider itself, so it opens that provider's sign-in. */
export const connectSubscriptionLinkingProvider$ = command(
  async (
    { get, set },
    source: SubscriptionLinkingSource,
    provider: LinkableSubscriptionProvider,
    signal: AbortSignal,
  ) => {
    if (!(await get(subscriptionLinkingEnabled$))) {
      return;
    }
    captureSubscriptionLinkingEvent("provider_selected", source, provider);
    const args = { mode: "connect" as const };
    if (provider === "codex-oauth-token") {
      await set(openCodexDeviceAuthDialogPersonal$, args, signal);
      return;
    }
    await set(openClaudeCodeDeviceAuthDialogPersonal$, args, signal);
  },
);

/** The model panel's Manage plans opens Models, which lists both. */
export const openSubscriptionLinkingSettings$ = command(
  async ({ set }, source: "composer_model_panel", signal: AbortSignal) => {
    captureSubscriptionLinkingEvent("entry_clicked", source);
    await set(openSettingsDialogAt$, "model", signal);
  },
);
