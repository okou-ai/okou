import {
  loadMarketingHandoff$,
  legacyPrompt$,
  importSelectedLegacyPromptFiles$,
  finishLegacyPrompt$,
} from "../prompt-page/marketing-handoff.ts";
import { modelsV2Contract } from "@okouai/api-contracts/client/models";
import { onboardingCompleteContract } from "@okouai/api-contracts/client/onboarding";
import { orgContract } from "@okouai/api-contracts/client/org-routes";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/client/realtime";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { resolvePlatformEnvironment } from "../../lib/platform-host.ts";
import { discardApiBootstrapResponse } from "../api-client-base.ts";
import { apiClient$ } from "../api-client.ts";
import { browserTimeZone$ } from "../locale-formatters.ts";
import { invalidateUserModels$, userModels$ } from "../external/user-models.ts";
import type { PersistedAttachment } from "@okouai/api-contracts/contracts/chat-threads";
import { isV2ModelAvailable } from "@okouai/api-contracts/contracts/v2-model-helpers";
import { sendNewThread$ } from "../chat-page/optimistic-chat-thread-page.ts";
import { rootSignal$ } from "../root-signal.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  promptModelSelectionFromParam,
  resolvePromptGenerationTemplate$,
} from "../prompt-page/prompt-page-setup.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { buildDraftPersistencePayload } from "../okou-page/draft-persistence.ts";
import {
  onboardingPrefill$,
  createOnboardingPrefillDraft$,
  discardUnavailableOnboardingPrefill$,
} from "./onboarding-prefill.ts";
import {
  onboardingStatus$,
  reloadOnboardingStatus$,
} from "../okou-page/onboarding.ts";
import { refreshOrg$ } from "../org.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$, pathname$, searchParams$ } from "../route.ts";
import {
  clearSourcesFirstDraft$,
  sourcesFirstDraft$,
  updateSourcesFirstDraft$,
  type SubscriptionProvider,
} from "./onboarding-sources-first-state.ts";
import type { OnboardingIndustry } from "@okouai/core/onboarding-industry";
import {
  captureSourceOnboardingExperienceAnswered$,
  captureSourceOnboardingIndustrySelected$,
  captureSourceOnboardingPromptEdited$,
  captureSourceOnboardingStartClicked$,
} from "../bootstrap/source-onboarding-telemetry.ts";
import {
  hasUnresolvedOnboardingPastedFiles$,
  onboardingDraft$,
  onboardingPromptOutputs$,
  onboardingPromptTooLong$,
  onboardingRequestDraft$,
  type OnboardingFile,
} from "./onboarding-state.ts";
import {
  onboardingOutputSuffix,
  type StartingPromptOutput,
} from "./onboarding-output-format.ts";
import { MARKETING_HANDOFF_PROMPT_MAX_CHARS } from "@okouai/api-contracts/validators/marketing-handoffs";

const ONBOARDING_TRANSIENT_PARAMS = [
  "choice",
  "category",
  "workflow",
  "onboarding_billing",
  "onboarding_billing_session_id",
  "onboarding_note",
  "onboarding_template",
  "redeemCode",
  "skipOnboarding",
  "outputFormats",
] as const;

/**
 * The query a prompt handoff carries on, with every parameter that only
 * belonged to the onboarding step itself dropped, so an already-onboarded
 * visitor is handed the same URL wherever they arrive.
 */
function promptHandoffParams(searchParams: URLSearchParams): URLSearchParams {
  const next = new URLSearchParams(searchParams);
  for (const key of ONBOARDING_TRANSIENT_PARAMS) {
    next.delete(key);
  }
  return next;
}

export const completeOnboarding$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const onboardingClient = get(apiClient$)(onboardingCompleteContract);
    const timezone = get(browserTimeZone$) || "UTC";
    // The industry answer can be absent after a resumed run or a prompt
    // handoff.
    const { industry } = get(sourcesFirstDraft$);
    await accept(
      onboardingClient.complete({
        body: industry === null ? { timezone } : { timezone, industry },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    // Completion provisions organization state these routes read. Snapshots
    // prefetched into the onboarding page's HTML predate them.
    for (const route of [
      orgContract.get,
      platformRealtimeTokenContract.get,
      modelsV2Contract.list,
    ]) {
      discardApiBootstrapResponse(route.method, route.path);
    }
    set(refreshOrg$);
    set(invalidateUserModels$);
    set(reloadOnboardingStatus$);
    // The answers stay until the first chat replaces the step showing them. A
    // later onboarding visit or app start clears them for an onboarded user.
  },
);

export const continueToPromptOrHome$ = command(
  ({ set }, searchParams: URLSearchParams) => {
    const prompt =
      searchParams.get("handoff") || searchParams.get("prompt")?.trim();
    set(detachedNavigateTo$, prompt ? ROUTES.prompt : ROUTES.home, {
      searchParams: prompt
        ? promptHandoffParams(searchParams)
        : new URLSearchParams(),
      replace: true,
    });
  },
);

const internalAutomaticOnboarding$ = state<Promise<void>>(Promise.resolve());
export const automaticOnboarding$ = computed((get) => {
  return get(internalAutomaticOnboarding$);
});

const completeAutomaticOnboarding$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    const params = get(searchParams$);
    if (status.needsOnboarding) {
      await set(completeOnboarding$, signal);
      set(clearSourcesFirstDraft$);
    }
    set(continueToPromptOrHome$, params);
  },
);

export const startAutomaticOnboarding$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const operation = set(completeAutomaticOnboarding$, signal);
    set(internalAutomaticOnboarding$, operation);
    await operation;
  },
);

export const retryAutomaticOnboarding$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    set(reloadOnboardingStatus$);
    await set(startAutomaticOnboarding$, signal);
  },
);

/** Preview QA can enter the app without answering the onboarding questions. */
export const canSkipPreviewOnboarding$ = computed((get) => {
  return (
    get(pathname$) === ROUTES.onboarding &&
    resolvePlatformEnvironment() === "preview"
  );
});

export const skipPreviewOnboarding$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    if (!get(canSkipPreviewOnboarding$)) {
      return;
    }
    await set(completeOnboarding$, signal);
    set(clearSourcesFirstDraft$);
    set(detachedNavigateTo$, ROUTES.home, { replace: true });
  },
);

const restoreOnboardingRequestDraft$ = command(
  async (
    { get, set },
    hash: string | null,
    files: readonly OnboardingFile[],
    signal: AbortSignal,
  ) => {
    const owner = get(authenticatedSessionKey$);
    const checkOwner = () => {
      signal.throwIfAborted();
      if (owner !== get(authenticatedSessionKey$)) {
        throw new DOMException("Session changed", "AbortError");
      }
    };
    const handoff = hash
      ? (get(legacyPrompt$) ?? (await set(loadMarketingHandoff$, signal)))
      : null;
    checkOwner();
    if (hash && !handoff) {
      throw new Error("Marketing handoff has not been loaded");
    }
    const attachments: PersistedAttachment[] = [];
    const selected = files.filter((file) => {
      return "hash" in file;
    });
    if (handoff && selected.length > 0) {
      const indices = handoff.manifest.files.flatMap((original, index) => {
        return selected.some((file) => {
          return (
            file.hash === original.hash && file.filename === original.filename
          );
        })
          ? [index]
          : [];
      });
      const imported = await set(
        importSelectedLegacyPromptFiles$,
        indices,
        signal,
      );
      checkOwner();
      if (imported.length !== selected.length) {
        throw new Error("The handoff attachments could not be restored");
      }
      attachments.push(...imported);
    }
    attachments.push(
      ...files.filter((file) => {
        return "id" in file;
      }),
    );
    const draft = get(onboardingRequestDraft$);
    set(draft.clear$);
    await set(draft.restoreAttachments$, attachments, signal);
    checkOwner();
    if (get(draft.attachments$).length !== files.length) {
      throw new Error(
        i18n.t(($) => {
          return $.onboarding.prefillSendFailed;
        }),
      );
    }
    return { draft, attachments, handoff };
  },
);

const validateOnboardingModel$ = command(
  async ({ get }, model: string | null | undefined, signal: AbortSignal) => {
    if (!model) {
      return;
    }
    const models = await get(userModels$);
    signal.throwIfAborted();
    if (
      !models.models.some((choice) => {
        return choice.id === model && isV2ModelAvailable(choice);
      })
    ) {
      throw new Error(
        i18n.t(($) => {
          return $.chat.composer.selectedModelUnavailableToast;
        }),
      );
    }
  },
);

/**
 * Leaves onboarding for its first request. Finishing the flow is what marks
 * onboarding complete, so the request goes out after it: otherwise
 * `needsOnboarding` stays true and the bootstrap guard returns the user to
 * onboarding on the next load. When completion fails the rejected command
 * keeps the user on the step with their input intact.
 */
const runOnboardingRequest$ = command(
  async (
    { get, set },
    request: string,
    template: string | null,
    outputs: readonly StartingPromptOutput[],
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const prompt = request + outputs.map(onboardingOutputSuffix).join("");
    // Guard the command as well as the controls, before resolving, saving or
    // completing anything. Output instructions count toward the wire limit.
    if (prompt.length > MARKETING_HANDOFF_PROMPT_MAX_CHARS) {
      throw new Error(
        i18n.t(($) => {
          return $.onboarding.sourcesFirst.prompt.tooLong;
        }),
      );
    }
    if (get(hasUnresolvedOnboardingPastedFiles$)) {
      return;
    }
    const searchParams = get(searchParams$);
    const handoffParams = promptHandoffParams(searchParams);
    const files =
      searchParams.has("handoff") || searchParams.has("prompt")
        ? get(onboardingDraft$).files
        : [];
    if (!searchParams.get("handoff") && files.length === 0) {
      handoffParams.set("prompt", prompt);
      if (template) {
        handoffParams.set("template", template);
      } else {
        handoffParams.delete("template");
      }
      await set(completeOnboarding$, signal);
      set(detachedNavigateTo$, ROUTES.prompt, {
        searchParams: handoffParams,
        replace: true,
      });
      return;
    }

    const owner = get(authenticatedSessionKey$);
    const checkOwner = () => {
      signal.throwIfAborted();
      if (owner !== get(authenticatedSessionKey$)) {
        throw new DOMException("Session changed", "AbortError");
      }
    };
    const { draft, attachments, handoff } = await set(
      restoreOnboardingRequestDraft$,
      searchParams.get("handoff"),
      files,
      signal,
    );
    checkOwner();
    const resolvedTemplate = await set(
      resolvePromptGenerationTemplate$,
      template,
      signal,
    );
    checkOwner();
    const model = handoff?.manifest.options.model ?? searchParams.get("model");
    if (!template || resolvedTemplate) {
      await set(validateOnboardingModel$, model, signal);
      checkOwner();
    }
    await set(completeOnboarding$, signal);
    checkOwner();
    for (const key of ["prompt", "handoff", "model", "template", "connector"]) {
      handoffParams.delete(key);
    }
    if (template && !resolvedTemplate) {
      // Retired styles keep the edited brief and selected files in the composer.
      const persisted = buildDraftPersistencePayload({
        input: prompt,
        editorDocument: null,
        restoredUserMessage: null,
        attachments,
        voiceClipIds: [],
      });
      const workspaceDraft = await set(ensureDraft$, signal);
      checkOwner();
      await set(
        workspaceDraft.draft.prependComposerDraft$,
        {
          draftUserMessage: persisted.userMessage,
          draftAttachments: persisted.attachments,
        },
        signal,
      );
      checkOwner();
      set(detachedNavigateTo$, ROUTES.home, {
        searchParams: handoffParams,
        replace: true,
      });
      return;
    }
    const sent = await set(
      sendNewThread$,
      {
        prompt,
        draft,
        preserveWorkspaceDraft: true,
        modelSelection: promptModelSelectionFromParam(model),
        generationTemplate: resolvedTemplate?.template,
        generationTemplateTitleSnapshot: resolvedTemplate?.titleSnapshot,
        routeSearchParams: handoffParams,
        ...(handoff
          ? {
              onOptimisticSend: () => {
                return set(finishLegacyPrompt$, handoff);
              },
            }
          : {}),
      },
      get(rootSignal$),
    );
    signal.throwIfAborted();
    if (!sent) {
      throw new Error(
        i18n.t(($) => {
          return $.onboarding.prefillSendFailed;
        }),
      );
    }
  },
);

/** The UUID changes where the draft comes from, not the prompt step or its controls. */
export const sendOnboardingPrefillRequest$ = command(
  async (
    { get, set },
    request: {
      readonly prompt: string;
      readonly files: readonly OnboardingFile[];
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const prefill = get(onboardingPrefill$);
    if (!prefill) {
      throw new DOMException("Prefill changed", "AbortError");
    }
    const { prompt, files } = request;
    if (!prompt.trim() && !files.length) {
      return;
    }
    const model = prefill.manifest?.model;
    await set(validateOnboardingModel$, model, signal);
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (prefill !== get(onboardingPrefill$)) {
      throw new DOMException("Prefill changed", "AbortError");
    }
    if (status.needsOnboarding) {
      await set(completeOnboarding$, signal);
    }
    const draft = await set(createOnboardingPrefillDraft$, files, signal);
    if (!draft) {
      await set(discardUnavailableOnboardingPrefill$, signal);
      return;
    }
    const sent = await set(
      sendNewThread$,
      {
        prompt,
        draft,
        preserveWorkspaceDraft: true,
        modelSelection: promptModelSelectionFromParam(model),
        routeSearchParams: new URLSearchParams(),
      },
      get(rootSignal$),
    );
    signal.throwIfAborted();
    if (!sent) {
      throw new Error(
        i18n.t(($) => {
          return $.onboarding.prefillSendFailed;
        }),
      );
    }
  },
);

/**
 * Combines the edited task and selected format only at submission. Capture
 * both before completion so the editable draft stays intact during handoff.
 */
export const runPromptOnboarding$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    if (get(searchParams$).has("prefill")) {
      if (get(onboardingPromptTooLong$)) {
        throw new Error(
          i18n.t(($) => {
            return $.onboarding.sourcesFirst.prompt.tooLong;
          }),
        );
      }
      if (get(hasUnresolvedOnboardingPastedFiles$)) {
        return;
      }
      const { prompt, files } = get(onboardingDraft$);
      await set(
        sendOnboardingPrefillRequest$,
        {
          prompt:
            prompt +
            get(onboardingPromptOutputs$).map(onboardingOutputSuffix).join(""),
          files,
        },
        signal,
      );
      return;
    }
    const { prompt } = get(onboardingDraft$);
    const output = get(onboardingPromptOutputs$);
    const template = get(searchParams$).get("handoff")
      ? (get(legacyPrompt$)?.manifest.options.template ?? null)
      : get(searchParams$).get("template")?.trim() || null;
    await set(runOnboardingRequest$, prompt, template, output, signal);
  },
);

export const selectSourcesFirstIndustry$ = command(
  ({ set }, industry: OnboardingIndustry): void => {
    set(updateSourcesFirstDraft$, {
      industry,
      startingPromptDraft: "",
      startingPromptKey: "",
      recommendationJobId: null,
      recommendationStartedAt: null,
    });
    set(captureSourceOnboardingIndustrySelected$, industry);
  },
);

export const answerSourcesFirstExperience$ = command(
  (
    { set },
    answer:
      | { readonly experienced: false; readonly provider: null }
      | {
          readonly experienced: true;
          readonly provider: SubscriptionProvider;
        },
  ): void => {
    set(updateSourcesFirstDraft$, answer);
    set(
      captureSourceOnboardingExperienceAnswered$,
      answer.experienced,
      answer.provider,
    );
  },
);

export const editSourcesFirstStartingPrompt$ = command(
  ({ set }, next: string, promptKey: string): void => {
    set(updateSourcesFirstDraft$, {
      startingPromptKey: promptKey,
      startingPromptDraft: next,
    });
    set(captureSourceOnboardingPromptEdited$, next.length);
  },
);

export const startSourcesFirstOnboardingRequest$ = command(
  async ({ get, set }, text: string, signal: AbortSignal): Promise<void> => {
    const request = text.trim();
    // The request's length, never the request itself.
    set(captureSourceOnboardingStartClicked$, request.length);
    const output = get(sourcesFirstDraft$).startingPromptOutput;
    // Starting it completes onboarding first: an owner completes the
    // workspace's onboarding; a member completes only their own.
    await set(
      runOnboardingRequest$,
      request,
      null,
      output ? [output] : [],
      signal,
    );
  },
);
