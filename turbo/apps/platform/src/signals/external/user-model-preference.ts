import { command, computed, state } from "ccstate";
import {
  DEFAULT_IMAGE_MODEL,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import type { UserPreferenceChangedPayload } from "@okouai/api-contracts/contracts/realtime";
import { userPreferenceChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import type {
  UpdateUserModelPreferenceRequest,
  UserModelPreferenceResponse,
} from "@okouai/api-contracts/contracts/user-model-preference";
import { userModelPreferenceContract } from "@okouai/api-contracts/client/user-model-preference";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { accept } from "../../lib/accept.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";

const internalReloadUserModelPreference$ = state(0);
const confirmedImageModel$ = state<{
  readonly sessionKey: string | null;
  readonly selectedImageModel: ImageModel | null;
  readonly updatedAt: string;
} | null>(null);

export const confirmImageModelPreference$ = command(
  ({ get, set }, preference: UserModelPreferenceResponse) => {
    if (preference.updatedAt !== null) {
      set(confirmedImageModel$, {
        sessionKey: get(authenticatedSessionKey$),
        selectedImageModel: preference.selectedImageModel,
        updatedAt: preference.updatedAt,
      });
    }
  },
);

export const userModelPreference$ = computed(async (get) => {
  get(internalReloadUserModelPreference$);
  const createClient = get(apiClient$);
  const client = createClient(userModelPreferenceContract, {
    apiBase: "api",
  });
  const result = await accept(client.get(), [200]);
  return result.body;
});

/**
 * The image model built-in image generation uses for this member: their
 * Settings choice, else the catalog default. Runs resolve the same two layers.
 */
export const effectiveImageModel$ = computed(
  async (get): Promise<ImageModel> => {
    const sessionKey = get(authenticatedSessionKey$);
    const confirmed = get(confirmedImageModel$);
    const preference = await get(userModelPreference$);
    // A refresh can still observe a version older than the completed write.
    if (
      confirmed &&
      confirmed.sessionKey === sessionKey &&
      (preference.updatedAt === null ||
        Date.parse(preference.updatedAt) < Date.parse(confirmed.updatedAt))
    ) {
      return confirmed.selectedImageModel ?? DEFAULT_IMAGE_MODEL;
    }
    return preference.selectedImageModel ?? DEFAULT_IMAGE_MODEL;
  },
);

export const reloadUserModelPreference$ = command(({ set }) => {
  set(internalReloadUserModelPreference$, (value) => {
    return value + 1;
  });
});

export const reconcileConfirmedImageModel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const confirmed = get(confirmedImageModel$);
    if (!confirmed || confirmed.sessionKey !== get(authenticatedSessionKey$)) {
      return;
    }
    const preference = await get(userModelPreference$);
    signal.throwIfAborted();
    if (
      get(confirmedImageModel$) === confirmed &&
      preference.updatedAt !== null &&
      Date.parse(preference.updatedAt) >= Date.parse(confirmed.updatedAt)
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
    const client = createClient(userModelPreferenceContract, {
      apiBase: "api",
    });
    const result = await accept(
      client.update({
        body: update,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    // Cross-device/default-model writes are reflected via the
    // `userPreferenceChanged` realtime topic; do not reload the local cache
    // here (the initiating session receives the push like any other).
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
      set(reloadUserModelPreference$);
      await set(reconcileConfirmedImageModel$, signal);
    }
    return false;
  },
);

export const setupUserPreferenceRealtime$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyPayloadLoop$,
      {
        topic: "userPreferenceChanged",
        loopCommand$: handleUserPreferenceChanged$,
      },
      signal,
    );
  },
);
