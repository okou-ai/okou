import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, type Command } from "ccstate";
import { captureSubscriptionLinkingEvent } from "../../lib/posthog.ts";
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

/** All personal subscriptions shown in composer model groups. */
export const PERSONAL_SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  [...SUBSCRIPTION_PROVIDERS, "antigravity"];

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
    signal.throwIfAborted();
    captureSubscriptionLinkingEvent("provider_selected", source, provider);
    const args = { mode: "connect" as const };
    if (provider === "codex-oauth-token") {
      await set(openCodexDeviceAuthDialogPersonal$, args, signal);
      return;
    }
    await set(openClaudeCodeDeviceAuthDialogPersonal$, args, signal);
  },
);

/** Release the model picker before either destination takes focus. */
export const chooseModelSubscription$ = command(
  async (
    { set },
    setPickerOpen$: Command<void, [boolean]>,
    provider: LinkableSubscriptionProvider | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(setPickerOpen$, false);
    if (provider) {
      await set(
        connectSubscriptionLinkingProvider$,
        "composer_model_panel",
        provider,
        signal,
      );
      return;
    }
    set(trackSubscriptionLinkingOpened$, "composer_model_panel");
    await set(openSettingsDialogAt$, "model", signal);
  },
);
