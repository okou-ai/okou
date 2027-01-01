import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, type Command } from "ccstate";
import { captureSubscriptionLinkingEvent } from "../../lib/posthog.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { thirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import {
  personalAccountGroups,
  personalAccountChanges$,
  type PersonalAccountGroup,
} from "./personal-accounts.ts";
import {
  antigravitySignInDialog$,
  openAntigravitySignIn$,
} from "./settings/antigravity-device-auth.ts";
import {
  claudeCodeDeviceAuthDialogStatePersonal$,
  openClaudeCodeDeviceAuthDialogPersonal$,
} from "./settings/claude-code-device-auth.ts";
import {
  codexDeviceAuthDialogStatePersonal$,
  openCodexDeviceAuthDialogPersonal$,
} from "./settings/codex-device-auth.ts";
import { grokDialog$, openGrokSignIn$ } from "./settings/grok-device-auth.ts";
import type { PersonalDeviceAuthArgs } from "./settings/personal-device-dialog.ts";

export type SubscriptionLinkingSource =
  "composer_model_slot" | "composer_model_panel" | "account_menu" | "me_page";

export const SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  ["codex-oauth-token", "claude-code-oauth-token"];

export const PERSONAL_SUBSCRIPTION_PROVIDERS: readonly PersonalSubscriptionProviderType[] =
  [...SUBSCRIPTION_PROVIDERS, "antigravity"];

const providers: readonly SubscriptionLinkingProvider[] = [
  ...PERSONAL_SUBSCRIPTION_PROVIDERS,
  "grok",
];

const signIn = Object.freeze({
  "codex-oauth-token": openCodexDeviceAuthDialogPersonal$,
  "claude-code-oauth-token": openClaudeCodeDeviceAuthDialogPersonal$,
  antigravity: openAntigravitySignIn$,
  grok: openGrokSignIn$,
});

// The Grok preview has identities but no runnable model provider.
export type SubscriptionLinkingProvider = keyof typeof signIn;

const signInOpen$ = computed((get) => {
  return (
    get(codexDeviceAuthDialogStatePersonal$).open ||
    get(claudeCodeDeviceAuthDialogStatePersonal$).open ||
    get(antigravitySignInDialog$) !== null ||
    get(grokDialog$).open
  );
});

export const openPersonalSignIn$ = command(
  async (
    { get, set },
    provider: SubscriptionLinkingProvider,
    args: PersonalDeviceAuthArgs,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    // Addition eligibility belongs to the entry that read the account list.
    // A reconnect already names its account and can supersede a closing session.
    if (get(signInOpen$)) {
      return;
    }
    await set(signIn[provider], args, signal);
  },
);

export const subscriptionLinkingEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[
    FeatureSwitchKey.SubscriptionLinkingEntry
  ];
});

export const subscriptionLinkingAccounts$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  if (!features[FeatureSwitchKey.SubscriptionLinkingEntry]) {
    return null;
  }
  const accounts = await get(thirdPartySubscriptions$);
  const groups = personalAccountGroups(accounts, features);
  const unlinked =
    accounts.subscriptions.length === 0 && accounts.grokAccounts.length === 0;
  const marks = providers.filter((provider) => {
    return groups[provider]?.accounts.length === 0;
  });
  return { groups, marks, unlinked };
});

export type AccountAddition = "hidden" | "busy" | "disabled" | "ready";

export const personalAccountAction$ = computed((get) => {
  const { cancelling, revision, cancellation } = get(personalAccountChanges$);
  const open = get(signInOpen$);
  return (group: PersonalAccountGroup | null): AccountAddition => {
    if (!group?.canAdd) {
      return "hidden";
    }
    if (open || cancelling.includes(group.provider)) {
      return "busy";
    }
    if (group.revision !== revision) {
      // Only the list immediately preceding this cancellation is still proof
      // for other providers. An intervening approval or push invalidates it.
      if (cancellation?.previous !== group.revision) {
        return "disabled";
      }
      if (cancellation.provider === group.provider) {
        return "busy";
      }
    }
    return group.accounts.length >= 10 ? "disabled" : "ready";
  };
});

export const trackSubscriptionLinkingOpened$ = command(
  (_, source: SubscriptionLinkingSource) => {
    captureSubscriptionLinkingEvent("entry_clicked", source);
  },
);

/** Recheck the rendered account decision without waiting on a newer list.
 * A click must never queue a dialog behind a different sign-in. */
export const addPersonalAccount$ = command(
  async (
    { get, set },
    group: PersonalAccountGroup | null,
    source: SubscriptionLinkingSource | null,
    signal: AbortSignal,
  ) => {
    if (!group) {
      return;
    }
    const { provider, feature } = group;
    if (source && !(await get(subscriptionLinkingEnabled$))) {
      return;
    }
    if (feature && !(await get(featureSwitches$))[feature]) {
      return;
    }
    signal.throwIfAborted();
    if (get(personalAccountAction$)(group) !== "ready") {
      return;
    }
    if (source) {
      captureSubscriptionLinkingEvent("provider_selected", source, provider);
    }
    await set(openPersonalSignIn$, provider, { mode: "connect" }, signal);
  },
);

/** Release the model picker before the provider sign-in takes focus. */
export const chooseModelSubscription$ = command(
  async (
    { set },
    setPickerOpen$: Command<void, [boolean]>,
    group: PersonalAccountGroup | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(setPickerOpen$, false);
    await set(addPersonalAccount$, group, "composer_model_panel", signal);
  },
);
