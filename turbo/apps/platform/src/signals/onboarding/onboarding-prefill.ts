import { prefillsContract } from "@okouai/api-contracts/client/prefills";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { command, computed, state } from "ccstate";
import { uuidv4 } from "zod";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { createDraftSignals } from "../okou-page/chat-draft.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$, clerkUser$ } from "../auth.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import type { OnboardingFile } from "./onboarding-state.ts";

interface OnboardingPrefill {
  readonly id: string | null;
  readonly owner: string | null;
  readonly intentId: string;
  readonly manifest: PrefillManifest | null;
}

const internalPrefill$ = state<OnboardingPrefill | null>(null);
export const onboardingPrefill$ = computed((get) => {
  const prefill = get(internalPrefill$);
  return get(searchParams$).has("prefill") &&
    prefill?.owner === get(authenticatedSessionKey$)
    ? prefill
    : null;
});

/** Resolve the new transport into the existing onboarding draft, without importing files. */
export const loadOnboardingPrefill$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const values = get(searchParams$).getAll("prefill");
    const id =
      values.length === 1 ? uuidv4().safeParse(values[0]).data : undefined;
    const owner = get(authenticatedSessionKey$);
    const member = get(clerkUser$);
    const response = id
      ? await accept(
          get(apiClient$)(prefillsContract).resolve({
            body: { id },
            fetchOptions: { signal },
          }),
          [200, 400, 403, 404],
          signal,
        )
      : null;
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$) || member !== get(clerkUser$)) {
      throw new DOMException("Session changed", "AbortError");
    }
    const prefill: OnboardingPrefill = {
      id: id ?? null,
      owner,
      intentId: crypto.randomUUID(),
      manifest: response?.status === 200 ? response.body : null,
    };
    set(internalPrefill$, prefill);
    signal.addEventListener(
      "abort",
      () => {
        if (get(internalPrefill$) === prefill) {
          set(internalPrefill$, null);
        }
      },
      { once: true },
    );
    if (!prefill.manifest) {
      await set(discardUnavailableOnboardingPrefill$, signal);
      return null;
    }
    return prefill;
  },
);

export const discardUnavailableOnboardingPrefill$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const prefill = get(onboardingPrefill$);
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (!prefill || prefill !== get(onboardingPrefill$)) {
      throw new DOMException("Prefill changed", "AbortError");
    }
    toast.warning(
      i18n.t(($) => {
        return $.onboarding.handoffUnavailable;
      }),
    );
    set(
      detachedNavigateTo$,
      status.needsOnboarding ? ROUTES.onboarding : ROUTES.home,
      {
        replace: true,
      },
    );
  },
);

export const createOnboardingPrefillDraft$ = command(
  async (
    { get, set },
    files: readonly OnboardingFile[],
    signal: AbortSignal,
  ) => {
    const prefill = get(onboardingPrefill$);
    if (!prefill) {
      throw new DOMException("Prefill changed", "AbortError");
    }
    const checkOwner = () => {
      signal.throwIfAborted();
      if (prefill !== get(onboardingPrefill$)) {
        throw new DOMException("Prefill changed", "AbortError");
      }
    };
    const draft = createDraftSignals();
    const originalFiles = prefill.manifest?.files ?? [];
    const indices = originalFiles.flatMap((file, index) => {
      return files.includes(file) ? [index] : [];
    });
    const imported = [];
    if (prefill.id && indices.length > 0) {
      const result = await accept(
        get(apiClient$)(prefillsContract).importFiles({
          body: { id: prefill.id, intentId: prefill.intentId, indices },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      checkOwner();
      if (result.status === 404) {
        return null;
      }
      imported.push(...result.body.files);
    }
    // Pasted text is already a finalized private artifact.
    imported.push(
      ...files.filter((file) => {
        return "id" in file;
      }),
    );
    await set(draft.restoreAttachments$, imported, signal);
    checkOwner();
    if (get(draft.attachments$).length !== files.length) {
      throw new Error(
        i18n.t(($) => {
          return $.onboarding.prefillSendFailed;
        }),
      );
    }
    return draft;
  },
);
