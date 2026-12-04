import { userModelPreferenceContract } from "@okouai/api-contracts/client/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { isNetworkRequestError } from "../../lib/network-error.ts";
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

const imageModelSave$ = state<{
  readonly sessionKey: string;
  readonly model: ImageModel;
  readonly promise: Promise<void>;
} | null>(null);

export const pendingComposerImageModelSave$ = computed((get) => {
  const pending = get(imageModelSave$);
  return pending?.sessionKey === get(authenticatedSessionKey$) ? pending : null;
});

export const composerImageModelSelection$ = computed((get) => {
  return (
    get(pendingComposerImageModelSave$)?.model ?? get(effectiveImageModel$)
  );
});

const saveImageModel$ = command(
  async ({ get, set }, model: ImageModel, signal: AbortSignal) => {
    const assertCurrent = await get(authenticatedSessionGuard$);
    signal.throwIfAborted();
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
    if (!sessionKey || get(pendingComposerImageModelSave$)) {
      return;
    }
    const promise = set(saveImageModel$, model, signal);
    const pending = { sessionKey, model, promise };
    set(imageModelSave$, pending);
    using _clearPending = {
      [Symbol.dispose]() {
        if (get(imageModelSave$) === pending) {
          set(imageModelSave$, null);
        }
      },
    };
    const [result] = await Promise.allSettled([promise]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      // The shared API boundary handles HTTP errors. Network failures need
      // local feedback because the composer restores its previous selection.
      if (
        get(authenticatedSessionKey$) === sessionKey &&
        isNetworkRequestError(result.reason)
      ) {
        toast.error(
          i18n.t(($) => {
            return $.settings.paidTools.imageModel.saveError;
          }),
        );
      }
      throw result.reason;
    }
  },
);
