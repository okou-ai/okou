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
  invalidateUserModels$,
  reconcileConfirmedImageModel$,
} from "../external/user-models.ts";
import type { ComposerTaskChipsSignals } from "./composer-task-chips.ts";
import { composerTools$ } from "./composer-tools.ts";
import { createImageModelUpgradeDialogSignals } from "./image-model-picker.ts";
import { disabledPaidTools$ } from "./paid-tools.ts";

export const composerImageToggle$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.ComposerImageToggle];
});

export const imageGenerationEnabled$ = computed(async (get) => {
  return !(await get(disabledPaidTools$)).includes("image-generation");
});

export function createComposerImageModelPicker(
  taskChips: ComposerTaskChipsSignals,
) {
  return {
    visible$: computed(async (get) => {
      const task = get(taskChips.home.task$) ?? get(taskChips.task$);
      return (
        task === "image" &&
        ((await get(composerImageToggle$)) ||
          (await get(imageGenerationEnabled$)))
      );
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

const imageToolChange$ = state<{
  readonly sessionKey: string;
  readonly save: Promise<void>;
} | null>(null);

export const currentImageToolChange$ = computed((get) => {
  const change = get(imageToolChange$);
  return change?.sessionKey === get(authenticatedSessionKey$)
    ? change.save
    : undefined;
});

export const composerImageModelForRun$ = computed(async (get) => {
  // A send immediately after switching the tool must see the confirmed state.
  const change = get(currentImageToolChange$);
  if (change) {
    await Promise.allSettled([change]);
  }
  if (!get(currentImageModelChoice$) || !(await get(imageGenerationEnabled$))) {
    return undefined;
  }
  return await get(composerImageModelSelection$);
});

const saveImageModel$ = command(
  async (
    { get, set },
    model: ImageModel,
    previous: Promise<void> | null,
    enabling: boolean,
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
      { showErrorToast: enabling },
    );
    signal.throwIfAborted();
    assertCurrent();
    set(confirmImageModelPreference$, result.body);
    set(invalidateUserModels$);
    await set(reconcileConfirmedImageModel$, signal);
  },
);

const changeImageTool$ = command(
  async ({ get, set }, model: ImageModel | "off", signal: AbortSignal) => {
    const tools = await get(composerTools$);
    signal.throwIfAborted();
    if (!tools || !(await get(composerImageToggle$))) {
      return;
    }
    signal.throwIfAborted();
    tools.assertCurrent();
    if (model !== "off") {
      // Keep generation off if the chosen default cannot be persisted.
      await set(
        saveImageModel$,
        model,
        get(currentImageModelChoice$)?.save ?? null,
        true,
        signal,
      );
      signal.throwIfAborted();
      tools.assertCurrent();
      set(imageModelChoice$, {
        sessionKey: tools.key,
        model,
        save: null,
        saved: true,
      });
    }
    await set(tools.imageGeneration.update$, model !== "off", signal);
    if (model === "off") {
      set(imageModelChoice$, null);
    }
  },
);

export const selectComposerImageModel$ = command(
  async (
    { get, set },
    model: ImageModel | "off",
    wasOff: boolean,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    if (model === "off" || wasOff) {
      const save = set(changeImageTool$, model, signal);
      set(imageToolChange$, { sessionKey, save });
      return save;
    }
    const previous = get(currentImageModelChoice$)?.save ?? null;
    const save = set(saveImageModel$, model, previous, false, signal);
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
