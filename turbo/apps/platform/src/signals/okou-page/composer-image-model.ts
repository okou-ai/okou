import { userModelPreferenceContract } from "@okouai/api-contracts/client/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authenticatedSessionGuard$,
  authenticatedSessionKey$,
} from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  confirmImageModelPreference$,
  effectiveImageModel$,
  reconcileConfirmedImageModel$,
  reloadUserModelPreference$,
} from "../external/user-model-preference.ts";
import type { ComposerTaskChipsSignals } from "./composer-task-chips.ts";
import { createImageModelUpgradeDialogSignals } from "./image-model-picker.ts";
import { disabledPaidTools$ } from "./paid-tools.ts";

const composerImageModelPickerAvailable$ = computed(async (get) => {
  if (
    !(await get(featureSwitches$))[FeatureSwitchKey.ComposerImageModelPicker]
  ) {
    return false;
  }
  return !(await get(disabledPaidTools$)).includes("image-generation");
});

export function createComposerImageModelPicker(
  taskChips: ComposerTaskChipsSignals,
) {
  return {
    visible$: computed((get) => {
      const task = get(taskChips.home.task$) ?? get(taskChips.task$);
      return task === "image" ? get(composerImageModelPickerAvailable$) : false;
    }),
    upgrade: createImageModelUpgradeDialogSignals(),
  };
}

const imageModelChoice$ = state<{
  readonly sessionKey: string;
  readonly model: ImageModel;
  readonly save: Promise<void> | null;
  readonly saved: boolean;
} | null>(null);

const currentImageModelChoice$ = computed((get) => {
  const choice = get(imageModelChoice$);
  return choice?.sessionKey === get(authenticatedSessionKey$) ? choice : null;
});

export const composerImageModelSelection$ = computed((get) => {
  const choice = get(currentImageModelChoice$);
  return choice && !choice.saved ? choice.model : get(effectiveImageModel$);
});

export const composerImageModelForRun$ = computed(async (get) => {
  if (
    !get(currentImageModelChoice$) ||
    !(await get(composerImageModelPickerAvailable$))
  ) {
    return undefined;
  }
  return await get(composerImageModelSelection$);
});

const saveImageModel$ = command(
  async (
    { get, set },
    model: ImageModel,
    previous: Promise<void> | null,
    signal: AbortSignal,
  ) => {
    const assertCurrent = await get(authenticatedSessionGuard$);
    signal.throwIfAborted();
    // Serialize the writes so a slower request cannot overwrite a later selection.
    if (previous) {
      await Promise.allSettled([previous]);
      signal.throwIfAborted();
    }
    assertCurrent();
    const client = get(apiClient$)(userModelPreferenceContract, {
      apiBase: "api",
      getTokenGuard: () => {
        assertCurrent();
        return assertCurrent;
      },
    });
    const result = await accept(
      client.updateImageModel({
        body: { selectedImageModel: model },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    assertCurrent();
    set(confirmImageModelPreference$, result.body);
    set(reloadUserModelPreference$);
    await set(reconcileConfirmedImageModel$, signal);
  },
);

export const selectComposerImageModel$ = command(
  async ({ get, set }, model: ImageModel, signal: AbortSignal) => {
    signal.throwIfAborted();
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    const previous = get(currentImageModelChoice$)?.save ?? null;
    const save = set(saveImageModel$, model, previous, signal);
    const pending = { sessionKey, model, save, saved: false };
    set(imageModelChoice$, pending);
    const [result] = await Promise.allSettled([save]);
    signal.throwIfAborted();
    if (get(imageModelChoice$) === pending) {
      set(imageModelChoice$, {
        sessionKey,
        model,
        save: null,
        saved: result.status === "fulfilled",
      });
    }
  },
);
