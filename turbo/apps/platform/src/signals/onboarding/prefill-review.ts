import { prefillsContract } from "@okouai/api-contracts/client/prefills";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { command, state } from "ccstate";
import { createElement } from "react";
import { uuidv4 } from "zod";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { PrefillReviewPage } from "../../views/onboarding/prefill-review-page.tsx";
import { apiClient$ } from "../api-client.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { sendNewThread$ } from "../chat-page/optimistic-chat-thread-page.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { modelCatalog$ } from "../external/model-catalog.ts";
import { sendEvent$ } from "../marketing/events.ts";
import { createDraftSignals } from "../okou-page/chat-draft.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { updatePage$ } from "../react-router.ts";
import { rootSignal$ } from "../root-signal.ts";
import { searchParams$ } from "../route.ts";
import {
  completeOnboarding$,
  redeemOnboardingCode$,
} from "./onboarding-actions.ts";
import { claimSourcesFirstStartEvent$ } from "./onboarding-sources-first-state.ts";

function createReview(
  id: string | null,
  manifest: PrefillManifest | null,
  models: readonly { value: string; label: string }[],
  initialModel: string,
  owner: string | null,
) {
  const form$ = state({
    prompt: manifest?.prompt ?? "",
    model: initialModel,
    connector: manifest?.connector ?? "",
    indices:
      manifest?.files.map((_, index) => {
        return index;
      }) ?? [],
  });
  const intentId = crypto.randomUUID();
  const busy$ = state(false);
  const send$ = command(async ({ get, set }, signal: AbortSignal) => {
    const checkOwner = () => {
      signal.throwIfAborted();
      if (owner !== get(authenticatedSessionKey$)) {
        throw new DOMException("Session changed", "AbortError");
      }
    };
    checkOwner();
    const { prompt, model, connector, indices } = get(form$);
    if (!prompt.trim() && !indices.length) {
      return;
    }

    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    checkOwner();
    const code = status.isAdmin ? get(searchParams$).get("redeemCode") : null;
    if (status.needsOnboarding) {
      await set(completeOnboarding$, code, signal);
    } else if (code) {
      await set(redeemOnboardingCode$, code, signal);
    }
    signal.throwIfAborted();
    checkOwner();
    const draft = createDraftSignals();
    if (id && indices.length > 0) {
      const response = await accept(
        get(apiClient$)(prefillsContract).importFiles({
          body: { id, intentId, indices },
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      checkOwner();
      await set(draft.restoreAttachments$, response.body.files, signal);
      signal.throwIfAborted();
      checkOwner();
      if (get(draft.attachments$).length !== indices.length) {
        throw new Error("Selected attachments could not be restored");
      }
    }
    const mentions = connector
      .split(",")
      .filter(Boolean)
      .map((slug) => {
        return `[$${slug}](app://${slug})`;
      });
    const sendSignal = get(rootSignal$);
    const sent = await set(
      sendNewThread$,
      {
        prompt: [prompt, ...mentions].filter(Boolean).join(" "),
        draft,
        preserveWorkspaceDraft: true,
        modelSelection: model
          ? { selectedModel: model, modelSettings: {} }
          : null,
        generationTemplate: undefined,
        computerUseHostId: null,
        routeSearchParams: new URLSearchParams(),
      },
      sendSignal,
    );
    signal.throwIfAborted();
    if (!sent) {
      throw new Error("Unable to send this draft");
    }
  });
  const submit$ = command(({ get, set }, signal: AbortSignal) => {
    if (get(busy$)) {
      return Promise.resolve();
    }
    set(busy$, true);
    return set(send$, signal).finally(() => {
      set(busy$, false);
    });
  });
  return {
    form$,
    submit$,
    busy$,
    files:
      manifest?.files.map((file, slot) => {
        return { filename: file.filename, slot };
      }) ?? [],
    models,
    unavailable: !manifest,
  };
}
export type PrefillReview = ReturnType<typeof createReview>;

// Route-local state never replaces the member's existing composer draft.
export const setupPrefillReview$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const values = get(searchParams$).getAll("prefill");
    const id =
      values.length === 1 ? uuidv4().safeParse(values[0]).data : undefined;
    const owner = get(authenticatedSessionKey$);
    const response = id
      ? await accept(
          get(apiClient$)(prefillsContract).resolve({
            body: { id },
            fetchOptions: { signal },
          }),
          [200, 400, 403, 404],
        )
      : null;
    signal.throwIfAborted();
    const manifest = response?.status === 200 ? response.body : null;
    const catalog = manifest?.model ? await get(modelCatalog$) : null;
    const models =
      catalog?.activeModels.map((entry) => {
        return {
          value: entry.model,
          label: catalog.displayName(entry.model),
        };
      }) ?? [];
    const model = catalog?.resolve(manifest?.model) ?? "";
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$)) {
      throw new DOMException("Session changed", "AbortError");
    }
    if (status.needsOnboarding && set(claimSourcesFirstStartEvent$)) {
      set(sendEvent$, "onboarding-start");
    }
    const review = createReview(id ?? null, manifest, models, model, owner);
    set(updatePage$, createElement(PrefillReviewPage, { review }), "none");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.chat.newChat;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
