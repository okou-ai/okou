import { isV2ModelAvailable } from "@okouai/api-contracts/contracts/v2-model-helpers";
import { command, computed, type Computed } from "ccstate";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import {
  personalModelProvider$,
  reloadPersonalModelProvider$,
} from "./model-first-personal-oauth.ts";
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
    if (runModel) {
      return isV2ModelAvailable(runModel);
    }
    const status = (await get(personalModelProvider$))[selectedModel];
    return status === undefined || status.status === "connected";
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
      set(reloadPersonalModelProvider$);
      const status = (await get(personalModelProvider$))[selectedModel];
      signal.throwIfAborted();
      if (status === undefined || status.status === "connected") {
        return;
      }
      const authArgs =
        status.status === "needs_reconnect"
          ? {
              mode: "reconnect" as const,
              modelProviderId: status.credentialId,
            }
          : { mode: "connect" as const };
      switch (status.providerType) {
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
