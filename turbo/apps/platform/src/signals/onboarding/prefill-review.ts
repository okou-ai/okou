import { isMemberRunModelAvailable } from "@okouai/api-contracts/contracts/member-run-model";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { prefillsContract } from "@okouai/api-contracts/client/prefills";
import type { PrefillManifest } from "@okouai/api-contracts/contracts/prefills";
import { command, computed, state } from "ccstate";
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
import { availableRunModels$ } from "../external/run-models.ts";
import { modelCatalog$ } from "../external/model-catalog.ts";
import { sendEvent$ } from "../marketing/events.ts";
import { createDraftSignals } from "../okou-page/chat-draft.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { pageVersion$ } from "../page-signal.ts";
import { updatePage$ } from "../react-router.ts";
import { rootSignal$ } from "../root-signal.ts";
import { searchParams$ } from "../route.ts";
import {
  completeOnboarding$,
  redeemOnboardingCode$,
} from "./onboarding-actions.ts";
import { claimSourcesFirstStartEvent$ } from "./onboarding-sources-first-state.ts";

interface ReviewOrigin {
  id: string | null;
  owner: string | null;
}

interface ReviewForm {
  prompt: string;
  model: string;
  connector: string;
  indices: number[];
}

function createReviewControls() {
  const form$ = state<ReviewForm>({
    prompt: "",
    model: "",
    connector: "",
    indices: [],
  });
  const intentId = crypto.randomUUID();
  const draft = createDraftSignals();
  const busy$ = state(false);
  const send$ = command(
    async ({ get, set }, { id, owner }: ReviewOrigin, signal: AbortSignal) => {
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
      set(draft.clear$);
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
            ? {
                selectedModel: isAutoSelectedModel(model) ? null : model,
                modelSettings: {},
              }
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
    },
  );
  const submit$ = command(
    ({ get, set }, origin: ReviewOrigin, signal: AbortSignal) => {
      if (get(busy$)) {
        return Promise.resolve();
      }
      set(busy$, true);
      return set(send$, origin, signal).finally(() => {
        set(busy$, false);
      });
    },
  );
  return { form$, submit$, busy$ };
}

const reviewControls$ = computed((get) => {
  get(pageVersion$);
  return createReviewControls();
});

interface ReviewModelChoice {
  value: string;
  label: string;
}

interface ReviewModel {
  value: string;
  choices: ReviewModelChoice[];
  unavailable: ReviewModelChoice | null;
}

const resolveReviewModel$ = command(
  async (
    { get },
    requested: string | undefined,
    signal: AbortSignal,
  ): Promise<ReviewModel> => {
    if (!requested) {
      return { value: "", choices: [], unavailable: null };
    }
    const [catalog, { models }] = await Promise.all([
      get(modelCatalog$),
      get(availableRunModels$),
    ]);
    signal.throwIfAborted();
    const value = catalog.resolve(requested) ?? requested;
    const choices = models.filter(isMemberRunModelAvailable).map((model) => {
      return {
        value: model.model ?? AUTO_SELECTED_MODEL,
        label: model.modelLabel,
      };
    });
    const available = choices.some((choice) => {
      return choice.value === value;
    });
    return {
      value,
      choices,
      unavailable: available
        ? null
        : { value, label: catalog.displayName(value) },
    };
  },
);

function reviewForPage(
  controls: ReturnType<typeof createReviewControls>,
  origin: ReviewOrigin,
  manifest: PrefillManifest | null,
  model: ReviewModel,
) {
  return {
    ...controls,
    origin,
    files:
      manifest?.files.map((file, slot) => {
        return { filename: file.filename, slot };
      }) ?? [],
    models: model.choices,
    unavailableModel: model.unavailable,
    unavailable: !manifest,
  };
}
export type PrefillReview = ReturnType<typeof reviewForPage>;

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
    const model = await set(resolveReviewModel$, manifest?.model, signal);
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$)) {
      throw new DOMException("Session changed", "AbortError");
    }
    if (status.needsOnboarding && set(claimSourcesFirstStartEvent$)) {
      set(sendEvent$, "onboarding-start");
    }
    const controls = get(reviewControls$);
    const review = reviewForPage(
      controls,
      { id: id ?? null, owner },
      manifest,
      model,
    );
    set(controls.form$, {
      prompt: manifest?.prompt ?? "",
      model: model.value,
      connector: manifest?.connector ?? "",
      indices: review.files.map((file) => {
        return file.slot;
      }),
    });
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
