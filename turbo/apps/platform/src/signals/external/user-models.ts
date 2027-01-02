import type { ModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import type {
  V2ModelItem,
  V2ModelProvider,
  V2ModelsResponse,
} from "@okouai/api-contracts/contracts/models";
import {
  isV2ModelConfigurable,
  v2ModelProviderToSubscriptionType,
} from "@okouai/api-contracts/contracts/v2-model-helpers";
import type { UserPreferenceChangedPayload } from "@okouai/api-contracts/contracts/realtime";
import { userPreferenceChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import type {
  UpdateUserModelPreferenceRequest,
  UserModelPreferenceResponse,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { userModelPreferenceContract } from "@okouai/api-contracts/client/user-model-preference";
import {
  isAutoSelectedModel,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import { currentImageModelId } from "@okouai/api-contracts/contracts/image-models";
import {
  DEFAULT_IMAGE_MODEL,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { modelControlsContract } from "@okouai/api-contracts/client/model-controls";
import { apiClient$ } from "../api-client.ts";
import { authenticatedIdentity$, authenticatedSessionKey$ } from "../auth.ts";
import { setAblyLoop$, setAblyPayloadLoop$ } from "../realtime.ts";
import { createDeferredPromise } from "../utils.ts";

const internalReloadUserModels$ = state(0);
const reloadSubscriptions$ = state(0);
export const subscriptionReload$ = computed((get) => {
  return get(reloadSubscriptions$);
});

const subscriptionReloadWaiters$ = state<readonly (() => void)[]>([]);

export const invalidateSubscriptions$ = command(({ get, set }) => {
  set(reloadSubscriptions$, (value) => {
    return value + 1;
  });
  for (const wake of get(subscriptionReloadWaiters$)) {
    wake();
  }
});

// A switch can be waiting for a list that a realtime event supersedes.
// Wake the command on invalidation without cancelling the shared read.
export const waitForSubscriptionReadOrReload$ = command(
  async ({ get, set }, read: Promise<unknown>, signal: AbortSignal) => {
    const reloaded = createDeferredPromise<void>(signal);
    const wake = () => {
      if (!reloaded.settled()) {
        reloaded.resolve();
      }
    };
    set(subscriptionReloadWaiters$, [...get(subscriptionReloadWaiters$), wake]);
    await Promise.race([read, reloaded.promise]).finally(() => {
      set(subscriptionReloadWaiters$, (waiters) => {
        return waiters.filter((waiter) => {
          return waiter !== wake;
        });
      });
      wake();
    });
    signal.throwIfAborted();
  },
);

const refreshedUserModels$ = state<{
  readonly sessionKey: string | null;
  readonly revision: number;
  readonly data: V2ModelsResponse;
} | null>(null);

const confirmedImageModel$ = state<{
  readonly sessionKey: string | null;
  readonly selectedImageModel: ImageModel | null;
  readonly updatedAt: string;
} | null>(null);

// Identity can refresh without changing the active account. Keep the list
// cached until the session or the requested model revision actually changes.
const requestedUserModels$ = computed(async (get) => {
  get(internalReloadUserModels$);
  // Bypass Chromium's HTTP cache lock so a save doesn't wait for other tabs' push refreshes.
  const result = await accept(
    get(apiClient$)(modelControlsContract).models({
      fetchOptions: { cache: "no-store" },
    }),
    [200],
  );
  return result.body;
});

/**
 * Unified user models, narrowed capabilities, and saved preferences from
 * `GET /api/v2/models`.
 */
export const userModels$ = computed(async (get): Promise<V2ModelsResponse> => {
  const revision = get(internalReloadUserModels$);
  const sessionKey = get(authenticatedSessionKey$);
  const refreshed = get(refreshedUserModels$);
  if (
    refreshed !== null &&
    refreshed.sessionKey === sessionKey &&
    refreshed.revision === revision
  ) {
    return refreshed.data;
  }
  await get(authenticatedIdentity$);
  return get(requestedUserModels$);
});

const refreshUserModelsOnPush$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
    const sessionKey = get(authenticatedSessionKey$);
    const revision = get(internalReloadUserModels$);
    await get(authenticatedIdentity$);
    signal.throwIfAborted();
    const { body: data } = await accept(
      get(apiClient$)(modelControlsContract).models({
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (
      get(authenticatedSessionKey$) === sessionKey &&
      get(internalReloadUserModels$) === revision
    ) {
      set(refreshedUserModels$, {
        sessionKey,
        revision,
        data,
      });
    }
    return false;
  },
);

export const invalidateUserModels$ = command(({ set }) => {
  set(internalReloadUserModels$, (value) => {
    return value + 1;
  });
});

export const confirmImageModelPreference$ = command(
  ({ get, set }, preference: UserModelPreferenceResponse) => {
    if (preference.updatedAt !== null) {
      set(confirmedImageModel$, {
        sessionKey: get(authenticatedSessionKey$),
        selectedImageModel:
          preference.selectedExpandedImageModel ??
          preference.selectedImageModel,
        updatedAt: preference.updatedAt,
      });
    }
  },
);

/**
 * The image model built-in image generation uses for this member: their
 * Settings choice, else the catalog default. Runs resolve the same two layers.
 */
export const effectiveImageModel$ = computed(
  async (get): Promise<ImageModel> => {
    const sessionKey = get(authenticatedSessionKey$);
    const confirmed = get(confirmedImageModel$);
    const { preference } = await get(userModels$);
    const updatedAt = preference.updatedAt ?? null;
    // A refresh can still observe a version older than the completed write.
    if (
      confirmed &&
      confirmed.sessionKey === sessionKey &&
      (updatedAt === null ||
        Date.parse(updatedAt) < Date.parse(confirmed.updatedAt))
    ) {
      return (
        currentImageModelId(confirmed.selectedImageModel) ?? DEFAULT_IMAGE_MODEL
      );
    }
    return (
      currentImageModelId(
        preference.selectedExpandedImageModel ?? preference.selectedImageModel,
      ) ?? DEFAULT_IMAGE_MODEL
    );
  },
);

export const reconcileConfirmedImageModel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const confirmed = get(confirmedImageModel$);
    if (!confirmed || confirmed.sessionKey !== get(authenticatedSessionKey$)) {
      return;
    }
    const { preference } = await get(userModels$);
    signal.throwIfAborted();
    const updatedAt = preference.updatedAt ?? null;
    if (
      get(confirmedImageModel$) === confirmed &&
      updatedAt !== null &&
      Date.parse(updatedAt) >= Date.parse(confirmed.updatedAt)
    ) {
      set(confirmedImageModel$, null);
    }
  },
);

export const updateUserModelPreference$ = command(
  async (
    { get },
    update: UpdateUserModelPreferenceRequest,
    signal: AbortSignal,
  ): Promise<UserModelPreferenceResponse> => {
    const createClient = get(apiClient$);
    const client = createClient(userModelPreferenceContract);
    const result = await accept(
      client.update({
        body: update,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    return result.body;
  },
);

function payloadRequestsKindsReloadFor(
  payload: unknown,
  kinds: UserPreferenceChangedPayload["kinds"],
): boolean {
  const parsed = userPreferenceChangedPayloadSchema.safeParse(payload);
  if (!parsed.success) {
    return false;
  }
  return parsed.data.kinds.some((kind) => {
    return kinds.includes(kind);
  });
}

const handleUserPreferenceChanged$ = command(
  async ({ set }, payload: unknown, signal: AbortSignal): Promise<boolean> => {
    if (
      payloadRequestsKindsReloadFor(payload, [
        "defaultModel",
        "defaultImageModel",
      ])
    ) {
      await set(refreshUserModelsOnPush$, signal);
      signal.throwIfAborted();
      await set(reconcileConfirmedImageModel$, signal);
    }
    return false;
  },
);

const handleRunModelsChanged$ = command(
  async ({ set }, signal: AbortSignal): Promise<boolean> => {
    set(invalidateSubscriptions$);
    return await set(refreshUserModelsOnPush$, signal);
  },
);

export const setupUserModelsRealtime$ = command(
  ({ set }, signal: AbortSignal): void => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "runModelsChanged",
        loopCommand$: handleRunModelsChanged$,
      },
      signal,
    );
    set(
      setAblyPayloadLoop$,
      {
        scope: "member",
        topic: "userPreferenceChanged",
        loopCommand$: handleUserPreferenceChanged$,
      },
      signal,
    );
  },
);

export function findUserModel(
  data: V2ModelsResponse | null | undefined,
  selectedModel: string | null | undefined,
): V2ModelItem | undefined {
  return data?.models.find((candidate) => {
    return sameSelectedModel(candidate.id, selectedModel ?? null);
  });
}

export function userModelDisplayName(
  data: V2ModelsResponse | null | undefined,
  model: string | null | undefined,
): string {
  if (model === null || model === undefined || isAutoSelectedModel(model)) {
    return i18n.t(($) => {
      return $.settings.models.picker.auto;
    });
  }
  return findUserModel(data, model)?.name ?? model;
}

export function userModelShortName(
  data: V2ModelsResponse | null | undefined,
  model: string | null | undefined,
): string {
  if (model === null || model === undefined || isAutoSelectedModel(model)) {
    return i18n.t(($) => {
      return $.settings.models.picker.auto;
    });
  }
  return findUserModel(data, model)?.shortName ?? model;
}

export function v2ModelProviderIconType(
  provider: V2ModelProvider,
): ModelProviderType {
  return v2ModelProviderToSubscriptionType(provider) ?? "built-in";
}

export function userModelIconType(
  data: V2ModelsResponse | null | undefined,
  model: string | null | undefined,
): ModelProviderType | undefined {
  if (model === null || model === undefined || isAutoSelectedModel(model)) {
    return "built-in";
  }
  const entry = findUserModel(data, model);
  return entry ? v2ModelProviderIconType(entry.provider) : undefined;
}

export function userModelAllowedForPlan(model: V2ModelItem): boolean {
  return isV2ModelConfigurable(model);
}
