import { authenticatedSessionKey$ } from "../auth.ts";
import { command, computed, state } from "ccstate";
import type { OnboardingDraftPayload } from "@okouai/api-contracts/validators/onboarding";
import type { OnboardingSubscriptionProvider } from "@okouai/api-contracts/contracts/onboarding";
import type { OnboardingIndustry } from "@okouai/core/onboarding-industry";

import {
  STARTING_PROMPT_MAX_LENGTH,
  type OnboardingOutputFormat,
  type StartingPromptOutput,
} from "./onboarding-output-format.ts";
import { ROUTES, type RoutePath } from "../route-paths.ts";
import { detach, Reason, resetSignal } from "../utils.ts";
import {
  createServerOnboardingDraftSync,
  loadServerOnboardingDraft$,
} from "./onboarding-server-draft.ts";

interface SourcesFirstFlow {
  readonly isOwner: boolean;
  readonly developer: boolean;
}
export type SourcesFirstStep = Exclude<
  OnboardingDraftPayload["step"],
  "capabilities" | null
>;

export const SOURCES_FIRST_STEP_ROUTES: Readonly<
  Record<SourcesFirstStep, RoutePath>
> = {
  industry: ROUTES.onboarding,
  sources: ROUTES.onboardingSources,
  experience: ROUTES.onboardingExperience,
  skills: ROUTES.onboardingSkills,
  slack: ROUTES.onboardingSlack,
  ready: ROUTES.onboardingReady,
};

export type SubscriptionProvider = OnboardingSubscriptionProvider;

/** The other places a mention works, offered beside Slack on the same step. */
export type ChatChannelId = "telegram" | "imessage" | "teams" | "discord";

export interface SourcesFirstDraft extends Pick<
  OnboardingDraftPayload["answers"],
  "flow" | "skillImportKey" | "skillImportOutcome"
> {
  readonly industry: OnboardingIndustry | null;
  /** Null until the step is answered, so nothing is pre-chosen for the user. */
  readonly experienced: boolean | null;
  /**
   * The plan the answer names. Whether it is connected is the account's
   * answer, read from `/api/me/3rd-party-subscriptions`, never held here.
   */
  readonly provider: SubscriptionProvider | null;
  /** Edited copy of the matched starting prompt, kept across step changes. */
  readonly startingPromptDraft: string;
  /** The displayed seed the edit belongs to; any non-empty key owns later text. */
  readonly startingPromptKey: string;
  /** Selected format, kept separate from the task until submission. */
  readonly startingPromptOutput: StartingPromptOutput | null;
  /** The durable context-generation job started when the source step continues. */
  readonly recommendationJobId: string | null;
  /** Client wall-clock time when that generation attempt began; identifies it. */
  readonly recommendationStartedAt: number | null;
}

function emptyDraft(): SourcesFirstDraft {
  return {
    industry: null,
    experienced: null,
    provider: null,
    startingPromptDraft: "",
    startingPromptKey: "",
    startingPromptOutput: null,
    recommendationJobId: null,
    recommendationStartedAt: null,
  };
}

interface SourcesFirstDraftIdentity {
  readonly orgId: string;
  readonly userId: string;
}

function restoredDraft(
  saved: OnboardingDraftPayload["answers"] | null,
): SourcesFirstDraft {
  if (saved === null) {
    return emptyDraft();
  }
  const text = saved.startingPromptDraft;
  const range = saved.startingPromptOutput;
  // Only a valid recorded range owns format text; all other text stays editable.
  const output =
    range && range.start <= range.end && range.end <= text.length
      ? range
      : null;
  return {
    ...emptyDraft(),
    flow: saved.flow,
    skillImportKey: saved.skillImportKey,
    skillImportOutcome: saved.skillImportOutcome,
    industry: saved.industry,
    experienced: saved.experienced,
    provider: saved.provider,
    startingPromptDraft: output
      ? text.slice(0, output.start) + text.slice(output.end)
      : text,
    startingPromptKey: saved.startingPromptKey,
    startingPromptOutput: output
      ? { format: output.format, suffix: text.slice(output.start, output.end) }
      : null,
    recommendationJobId: saved.recommendationJobId,
    recommendationStartedAt: saved.recommendationStartedAt,
  };
}

const internalDraftIdentity$ = state<
  (SourcesFirstDraftIdentity & { sessionKey: string | null }) | null
>(null);
const internalDraft$ = state<SourcesFirstDraft>(emptyDraft());

const draftServerLifetime$ = resetSignal();
const internalStep$ = state<SourcesFirstStep | null>(null);
const serverSync$ = state<ReturnType<
  typeof createServerOnboardingDraftSync
> | null>(null);

/**
 * Restore answers once per identity/app lifetime. Only the entry page resumes
 * the saved step; explicit step URLs and Back keep their target.
 */
export const restoreSourcesFirstDraft$ = command(
  async (
    { get, set },
    identity: SourcesFirstDraftIdentity,
    signal: AbortSignal,
    rootSignal: AbortSignal,
  ): Promise<SourcesFirstStep | null> => {
    const active = get(internalDraftIdentity$);
    const sessionKey = get(authenticatedSessionKey$);
    if (
      active?.orgId === identity.orgId &&
      active.userId === identity.userId &&
      active.sessionKey === sessionKey
    ) {
      return null;
    }
    const remote = await set(loadServerOnboardingDraft$, identity, signal);
    signal.throwIfAborted();
    // Loading belongs to this page. Once installed, the writer follows the
    // member across steps until completion, an identity change or app disposal.
    if (!remote) {
      set(draftServerLifetime$);
    }
    set(
      serverSync$,
      remote
        ? createServerOnboardingDraftSync(
            remote,
            set(draftServerLifetime$, rootSignal),
          )
        : null,
    );

    // Older App builds can still save the tools step. Remove this mapping
    // once the App floor and rollback targets exclude those writers and
    // their last possible draft has expired (seven days). See #61003.
    const savedStep = remote?.snapshot?.step ?? null;
    const step = savedStep === "capabilities" ? "ready" : savedStep;
    set(internalDraftIdentity$, { ...identity, sessionKey });
    set(internalDraft$, restoredDraft(remote?.snapshot?.answers ?? null));
    set(internalStep$, step);
    return step;
  },
);

function draftAnswers(
  draft: SourcesFirstDraft,
): OnboardingDraftPayload["answers"] {
  const prompt =
    draft.startingPromptDraft + (draft.startingPromptOutput?.suffix ?? "");
  return {
    ...draft,
    startingPromptDraft: prompt,
    startingPromptOutput: draft.startingPromptOutput
      ? {
          format: draft.startingPromptOutput.format,
          start: draft.startingPromptDraft.length,
          end: prompt.length,
        }
      : null,
  };
}

const syncSourcesFirstDraft$ = command(({ get, set }): void => {
  const server = get(serverSync$);
  if (server) {
    detach(
      set(server, {
        answers: draftAnswers(get(internalDraft$)),
        step: get(internalStep$),
      }),
      Reason.Deferred,
      "save onboarding draft",
    );
  }
});

export const saveSourcesFirstStep$ = command(
  ({ get, set }, step: SourcesFirstStep): void => {
    const draft = get(internalDraft$);
    if (step === "skills" && !draft.skillImportKey) {
      set(internalDraft$, { ...draft, skillImportKey: crypto.randomUUID() });
    }
    if (get(internalDraftIdentity$) === null) {
      return;
    }
    set(internalStep$, step);
    set(syncSourcesFirstDraft$);
  },
);

export const clearSourcesFirstDraft$ = command(({ set }): void => {
  set(draftServerLifetime$);
  set(serverSync$, null);
  set(internalStep$, null);
  set(internalDraftIdentity$, null);
  set(internalDraft$, emptyDraft());
});

/**
 * Keep workspace role for funnel telemetry; both roles use the same steps.
 */
const internalOwner$ = state(true);

/**
 * One `onboarding-start` per application start, beside the draft it belongs
 * to: Back/Forward, a guard redirect and re-entering the flow all run a step
 * setup again, and attribution counts runs of the flow rather than step views.
 */
const internalStartEventSent$ = state(false);

/** Claims this run's single `onboarding-start`; true only for the first caller. */
export const claimSourcesFirstStartEvent$ = command(({ get, set }): boolean => {
  if (get(internalStartEventSent$)) {
    return false;
  }
  set(internalStartEventSent$, true);
  return true;
});

/** Transient screen state: this flow has no React-local state by convention. */
interface SourcesFirstUi {
  readonly importPromptShown: boolean;
}

const internalUi$ = state<SourcesFirstUi>({
  importPromptShown: false,
});

export const sourcesFirstUi$ = computed((get) => {
  return get(internalUi$);
});

export const updateSourcesFirstUi$ = command(
  ({ set }, patch: Partial<SourcesFirstUi>) => {
    set(internalUi$, (current) => {
      return { ...current, ...patch };
    });
  },
);

export const sourcesFirstFlow$ = computed((get): SourcesFirstFlow => {
  return {
    isOwner: get(internalOwner$),
    developer: get(internalDraft$).flow === "developer",
  };
});

export const setSourcesFirstFlow$ = command(
  ({ get, set }, flow: SourcesFirstFlow) => {
    set(internalOwner$, flow.isOwner);
    const draft = get(internalDraft$);
    const selected = flow.developer ? "developer" : "source_first";
    if (draft.flow !== selected) {
      set(internalDraft$, { ...draft, flow: selected });
    }
  },
);

export const sourcesFirstDraft$ = computed((get) => {
  return get(internalDraft$);
});

export const updateSourcesFirstDraft$ = command(
  (
    { get, set },
    patch: Partial<{
      -readonly [Key in keyof SourcesFirstDraft]: SourcesFirstDraft[Key];
    }>,
  ) => {
    const draft = get(internalDraft$);
    const next = { ...draft, ...patch };
    if (next.provider !== draft.provider) {
      next.skillImportOutcome = undefined;
    }
    if (patch.startingPromptKey === "") {
      next.startingPromptOutput = null;
    }
    set(internalDraft$, next);
    set(syncSourcesFirstDraft$);
  },
);

export const selectStartingPromptOutput$ = command(
  (
    { get, set },
    text: string,
    promptKey: string,
    format: OnboardingOutputFormat | null,
    instruction: string,
  ): void => {
    const output = get(internalDraft$).startingPromptOutput;
    if (output?.format === format) {
      return;
    }
    const suffix = format ? `\n\n${instruction}` : "";
    // A format must never truncate the user's task or exceed the persisted limit.
    if (text.length + suffix.length > STARTING_PROMPT_MAX_LENGTH) {
      return;
    }
    set(updateSourcesFirstDraft$, {
      startingPromptKey: promptKey,
      startingPromptDraft: text,
      startingPromptOutput: format ? { format, suffix } : null,
    });
  },
);

/** Navigation, progress and telemetry all follow the selected plan. */
export const sourcesFirstSteps$ = computed(
  (get): readonly SourcesFirstStep[] => {
    if (get(sourcesFirstFlow$).developer) {
      return ["experience", "ready"];
    }
    const { provider } = get(sourcesFirstDraft$);
    const plan: SourcesFirstStep[] =
      provider === null ? ["experience"] : ["experience", "skills"];
    return ["industry", "sources", ...plan, "slack", "ready"];
  },
);
