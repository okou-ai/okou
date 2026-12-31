import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, type Command } from "ccstate";
import { captureSubscriptionLinkingEvent } from "../../lib/posthog.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { thirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import {
  openAntigravitySignIn$,
  antigravitySignInEnabled$,
} from "./settings/antigravity-device-auth.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "./settings/claude-code-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "./settings/codex-device-auth.ts";
import {
  grokAccounts$,
  grokSignInEnabled$,
  openGrokSignIn$,
} from "./settings/grok-device-auth.ts";
import type { PersonalDeviceAuthArgs } from "./settings/personal-device-dialog.ts";

export type SubscriptionLinkingSource =
  "composer_model_slot" | "composer_model_panel" | "account_menu" | "me_page";

export const SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  ["codex-oauth-token", "claude-code-oauth-token"];

export const PERSONAL_SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  [...SUBSCRIPTION_PROVIDERS, "antigravity"];

const signIn = Object.freeze({
  "codex-oauth-token": openCodexDeviceAuthDialogPersonal$,
  "claude-code-oauth-token": openClaudeCodeDeviceAuthDialogPersonal$,
  antigravity: openAntigravitySignIn$,
  grok: openGrokSignIn$,
});

// The Grok preview supports sign-in without a runnable model provider.
export type SubscriptionLinkingProvider = keyof typeof signIn;

/** Each entry point decides when to offer sign-in. The provider owns the flow. */
export const openPersonalSignIn$ = command(
  async (
    { set },
    provider: SubscriptionLinkingProvider,
    args: PersonalDeviceAuthArgs,
    signal: AbortSignal,
  ) => {
    await set(signIn[provider], args, signal);
  },
);

export const linkableSubscriptions$ = computed(
  async (get): Promise<readonly SubscriptionLinkingProvider[]> => {
    const providers = (await get(antigravitySignInEnabled$))
      ? PERSONAL_SUBSCRIPTION_PROVIDERS
      : SUBSCRIPTION_PROVIDERS;
    return (await get(grokSignInEnabled$)) ? [...providers, "grok"] : providers;
  },
);

export const subscriptionLinkingEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[
    FeatureSwitchKey.SubscriptionLinkingEntry
  ];
});

export const subscriptionLinkingUnlinked$ = computed(async (get) => {
  if (!(await get(subscriptionLinkingEnabled$))) {
    return null;
  }
  const { subscriptions, grokAccounts } = await get(thirdPartySubscriptions$);
  return subscriptions.length === 0 && !grokAccounts?.length;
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
    provider: SubscriptionLinkingProvider,
    signal: AbortSignal,
  ) => {
    if (
      !(await get(subscriptionLinkingEnabled$)) ||
      !(await get(linkableSubscriptions$)).includes(provider) ||
      (provider === "grok" && (await get(grokAccounts$)).length > 0)
    ) {
      return;
    }
    signal.throwIfAborted();
    captureSubscriptionLinkingEvent("provider_selected", source, provider);
    await set(openPersonalSignIn$, provider, { mode: "connect" }, signal);
  },
);

/** Release the model picker before the provider sign-in takes focus. */
export const chooseModelSubscription$ = command(
  async (
    { set },
    setPickerOpen$: Command<void, [boolean]>,
    provider: SubscriptionLinkingProvider,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(setPickerOpen$, false);
    await set(
      connectSubscriptionLinkingProvider$,
      "composer_model_panel",
      provider,
      signal,
    );
  },
);
