import { prefillsContract } from "@okouai/api-contracts/client/prefills";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { command, computed, state } from "ccstate";
import { uuidv4 } from "zod";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { createDraftSignals } from "../okou-page/chat-draft.ts";
import { pageVersion$ } from "../page-signal.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { importOnboardingPastedFiles$ } from "./onboarding-state.ts";

interface OnboardingPrefill {
  readonly id: string | null;
  readonly owner: string | null;
  readonly pageVersion: number;
  readonly intentId: string;
  readonly manifest: PrefillManifest | null;
}

const internalPrefill$ = state<OnboardingPrefill | null>(null);
export const onboardingPrefill$ = computed((get) => {
  const prefill = get(internalPrefill$);
  return get(searchParams$).has("prefill") &&
    prefill?.pageVersion === get(pageVersion$) &&
    prefill.owner === get(authenticatedSessionKey$)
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
    const pageVersion = get(pageVersion$);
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
    if (owner !== get(authenticatedSessionKey$)) {
      throw new DOMException("Session changed", "AbortError");
    }
    const prefill: OnboardingPrefill = {
      id: id ?? null,
      owner,
      pageVersion,
      intentId: crypto.randomUUID(),
      manifest: response?.status === 200 ? response.body : null,
    };
    set(internalPrefill$, prefill);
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

// Keep these attachments separate from the member's existing workspace composer.
const prefillDraft$ = computed((get) => {
  get(pageVersion$);
  return createDraftSignals();
});

export const createOnboardingPrefillDraft$ = command(
  async (
    { get, set },
    files: readonly PrefillManifest["files"][number][],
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
    const draft = get(prefillDraft$);
    set(draft.clear$);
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
    // Long text pasted in the existing editor uses its existing upload transport.
    // Only these newly added files belong to that store; UUID files stay in theirs.
    const pastedFiles = files.filter((file) => {
      return !originalFiles.includes(file);
    });
    if (pastedFiles.length > 0) {
      imported.push(
        ...(await set(
          importOnboardingPastedFiles$,
          pastedFiles,
          prefill.intentId,
          signal,
        )),
      );
      checkOwner();
    }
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
