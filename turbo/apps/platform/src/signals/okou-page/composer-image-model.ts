import { userModelPreferenceContract } from "@okouai/api-contracts/client/user-model-preference";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authenticatedSessionGuard$,
  authenticatedSessionKey$,
} from "../auth.ts";
import {
  confirmImageModelPreference$,
  effectiveImageModel$,
  invalidateUserModels$,
  reconcileConfirmedImageModel$,
} from "../external/user-models.ts";
import { createDeferredPromise, throttleCommand } from "../utils.ts";
import { composerTools$ } from "./composer-tools.ts";
import { disabledPaidTools$ } from "./paid-tools.ts";

export const imageGenerationEnabled$ = computed(async (get) => {
  return !(await get(disabledPaidTools$)).includes("image-generation");
});

const imageModelChoice$ = state<{
  readonly sessionKey: string;
  readonly draft?: ImageModel;
  readonly toolReady?: Promise<void>;
} | null>(null);

const currentImageModelChoice$ = computed((get) => {
  const choice = get(imageModelChoice$);
  return choice?.sessionKey === get(authenticatedSessionKey$) ? choice : null;
});

export const composerImageModelDraft$ = computed((get) => {
  return get(currentImageModelChoice$)?.draft;
});

export const composerImageModelForRun$ = computed(async (get) => {
  // Sends wait for tool switches, but can use a model draft immediately.
  const ready = get(currentImageModelChoice$)?.toolReady;
  if (ready) {
    await ready;
  }
  if (!get(currentImageModelChoice$) || !(await get(imageGenerationEnabled$))) {
    return undefined;
  }
  return get(composerImageModelDraft$) ?? (await get(effectiveImageModel$));
});

const saveImageModel$ = command(
  async (
    { get, set },
    sessionKey: string,
    model: ImageModel,
    signal: AbortSignal,
  ) => {
    if (get(authenticatedSessionKey$) !== sessionKey) {
      throw new DOMException("Authenticated session changed", "AbortError");
    }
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
    set(invalidateUserModels$);
    await set(reconcileConfirmedImageModel$, signal);
  },
);

// Serialize writes per session, retaining the latest choice behind an active save.
const persistImageModel$ = throttleCommand(saveImageModel$, 0, (sessionKey) => {
  return sessionKey;
});

const changeImageTool$ = command(
  async ({ get, set }, model: ImageModel | "off", signal: AbortSignal) => {
    const tools = await get(composerTools$);
    signal.throwIfAborted();
    if (!tools) {
      return;
    }
    tools.assertCurrent();
    if (model !== "off") {
      // Keep generation off if the chosen default cannot be persisted.
      await set(persistImageModel$, tools.key, model, signal);
      signal.throwIfAborted();
      tools.assertCurrent();
    }
    await set(tools.imageGeneration.update$, model !== "off", signal);
    set(imageModelChoice$, model === "off" ? null : { sessionKey: tools.key });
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
    const previous = get(currentImageModelChoice$);
    if (!sessionKey || previous?.toolReady) {
      return;
    }
    if (model === "off" || wasOff) {
      const ready = createDeferredPromise<void>(signal);
      const choice = { sessionKey, toolReady: ready.promise };
      set(imageModelChoice$, choice);
      return await set(changeImageTool$, model, signal).finally(() => {
        if (get(imageModelChoice$) === choice) {
          set(imageModelChoice$, previous ? { sessionKey } : null);
        }
        if (!ready.settled()) {
          ready.resolve();
        }
      });
    }
    const choice = { sessionKey, draft: model };
    set(imageModelChoice$, choice);
    await set(persistImageModel$, sessionKey, model, signal).finally(() => {
      // Only the latest draft yields to the confirmed preference on success or failure.
      if (get(imageModelChoice$) === choice) {
        set(imageModelChoice$, { sessionKey });
      }
    });
  },
);
