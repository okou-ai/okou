import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import {
  isV2ModelAvailable,
  v2ModelAvailability,
  v2ModelProviderToSubscriptionType,
} from "@okouai/api-contracts/contracts/v2-model-helpers";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { command, computed, type Computed } from "ccstate";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import {
  reloadThirdPartySubscriptions$,
  thirdPartySubscriptions$,
} from "../external/third-party-subscriptions.ts";
import { openAntigravitySignIn$ } from "./settings/antigravity-device-auth.ts";
import { openClaudeCodeDeviceAuthDialogPersonal$ } from "./settings/claude-code-device-auth.ts";
import { openCodexDeviceAuthDialogPersonal$ } from "./settings/codex-device-auth.ts";

/**
 * Personal OAuth readiness for the provider behind `selectedModel$` (a null
 * selection counts as available) and the connect / reconnect dialog dispatch.
 */
export function createPersonalModelProviderAuthSignals(
  selectedModel$: Computed<Promise<string | null> | string | null>,
) {
  const oauthAvailable$ = computed(async (get): Promise<boolean> => {
    const selectedModel = await get(selectedModel$);
    if (selectedModel === null) {
      return true;
    }
    const models = await get(userModels$);
    const runModel = findUserModel(models, selectedModel);
    // The account list cannot supply a model missing from the catalog.
    return !runModel || isV2ModelAvailable(runModel);
  });

  const configure$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const selectedModel = await get(selectedModel$);
      signal.throwIfAborted();
      if (selectedModel === null) {
        return;
      }
      // Remote notices refresh only the cheap runModel projection. An explicit
      // configuration action needs the latest account before choosing a target.
      set(reloadThirdPartySubscriptions$);
      const [models, personal] = await Promise.all([
        get(userModels$),
        get(thirdPartySubscriptions$),
      ]);
      signal.throwIfAborted();
      if (isAutoSelectedModel(selectedModel)) {
        return;
      }
      // Keep the last eligible entry for an exact catalog key.
      let target:
        | { providerType: PersonalSubscriptionProviderType; reconnect: boolean }
        | undefined;
      for (const model of models.models) {
        if (model.id !== selectedModel) {
          continue;
        }
        const providerType = v2ModelProviderToSubscriptionType(model.provider);
        const availability = v2ModelAvailability(model);
        if (providerType !== null && availability !== "plan_restricted") {
          target = {
            providerType,
            reconnect: availability === "reconnect_required",
          };
        }
      }
      if (!target) {
        return;
      }
      const { providerType, reconnect } = target;
      const provider = personal.subscriptions.find((candidate) => {
        return candidate.type === providerType && candidate.isActive !== false;
      });
      if (provider && !provider.needsReconnect && !reconnect) {
        return;
      }
      const authArgs = provider
        ? { mode: "reconnect" as const, modelProviderId: provider.id }
        : { mode: "connect" as const };
      switch (providerType) {
        case "claude-code-oauth-token": {
          await set(openClaudeCodeDeviceAuthDialogPersonal$, authArgs, signal);
          return;
        }
        case "codex-oauth-token": {
          await set(openCodexDeviceAuthDialogPersonal$, authArgs, signal);
          return;
        }
        case "antigravity": {
          await set(openAntigravitySignIn$, authArgs, signal);
          return;
        }
      }
    },
  );

  return { oauthAvailable$, configure$ };
}
