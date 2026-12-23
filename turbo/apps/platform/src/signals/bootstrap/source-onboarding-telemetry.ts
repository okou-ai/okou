// Source-first onboarding funnel analytics. The `Onboarding: ` prefix is its
// own: `PaidOnboarding: ` stays reserved for the paid funnel's dashboards.
//
// Nothing a person typed is captured here. The starting prompt itself never
// leaves the browser; the funnel carries counts, lengths,
// connector slugs and the enum answers instead.
import { command, state } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { OnboardingIndustry } from "@okouai/core/onboarding-industry";
import type { OnboardingSubscriptionStatus } from "../onboarding/onboarding-subscription-connect.ts";
import { captureOnboardingEvent } from "../../lib/posthog.ts";
import {
  sourcesFirstDraft$,
  sourcesFirstFlow$,
  sourcesFirstSteps$,
  type ChatChannelId,
  type SourcesFirstStep,
  type SubscriptionProvider,
} from "../onboarding/onboarding-sources-first-state.ts";

type TelemetryProperties = Record<string, string | number | boolean>;

/**
 * Every event carries where in this run it happened. The step list is the
 * run's own branch, so `step_index` and `step_count` describe the flow the
 * person is actually walking rather than every step the flow can have.
 */
const captureStepEvent$ = command(
  (
    { get },
    step: SourcesFirstStep,
    name: string,
    properties: TelemetryProperties = {},
  ): void => {
    const flow = get(sourcesFirstFlow$);
    const steps = get(sourcesFirstSteps$);
    captureOnboardingEvent(name, {
      flow: flow.developer ? "developer" : "source_first",
      step_key: step,
      step_index: steps.indexOf(step),
      step_count: steps.length,
      route_path: window.location.pathname,
      is_owner: flow.isOwner,
      ...properties,
    });
  },
);

export const captureSourceOnboardingStepViewed$ = command(
  ({ set }, step: SourcesFirstStep): void => {
    set(captureStepEvent$, step, "StepViewed");
  },
);

/** Only a successful completion counts. A copied prompt is not an import. */
export const captureSourceOnboardingCompleted$ = command(
  ({ get, set }): void => {
    const { provider, skillImportOutcome } = get(sourcesFirstDraft$);
    set(captureStepEvent$, "ready", "Completed", {
      provider: provider ?? "none",
      skill_import:
        get(sourcesFirstFlow$).developer || !provider
          ? "not_offered"
          : (skillImportOutcome ?? "unknown"),
    });
  },
);

export const captureSourceOnboardingBack$ = command(
  ({ set }, step: SourcesFirstStep): void => {
    set(captureStepEvent$, step, "Back");
  },
);

export const captureSourceOnboardingSkipped$ = command(
  ({ set }, step: SourcesFirstStep): void => {
    set(captureStepEvent$, step, "Skip");
  },
);

export const captureSourceOnboardingIndustrySelected$ = command(
  ({ set }, industry: OnboardingIndustry): void => {
    set(captureStepEvent$, "industry", "IndustrySelected", { industry });
  },
);

/** The source card a connect came from, kept until that connect succeeds. */
const internalConnectStart$ = state<ConnectorSlug | null>(null);

export const captureSourceOnboardingConnectStarted$ = command(
  ({ set }, connectorSlug: ConnectorSlug): void => {
    set(internalConnectStart$, connectorSlug);
    set(captureStepEvent$, "sources", "SourceConnectStarted", {
      connector_slug: connectorSlug,
      source_origin: "grid",
    });
  },
);

export const captureSourceOnboardingConnected$ = command(
  ({ get, set }, connectorSlug: ConnectorSlug): void => {
    const started = get(internalConnectStart$);
    set(captureStepEvent$, "sources", "SourceConnected", {
      connector_slug: connectorSlug,
      // A connect that finished without a start of this run, for example one
      // returning from a provider after a reload, is reported as such rather
      // than credited to whichever control was used last.
      source_origin: started === connectorSlug ? "grid" : "unknown",
    });
  },
);

export const captureSourceOnboardingExperienceAnswered$ = command(
  (
    { set },
    experienced: boolean,
    provider: SubscriptionProvider | null,
  ): void => {
    set(captureStepEvent$, "experience", "ExperienceAnswered", {
      experienced,
      provider: provider ?? "none",
    });
  },
);

/** The prompt element has actually mounted in the skills step. */
export const captureSourceOnboardingImportPromptShown$ = command(
  ({ set }): void => {
    set(captureStepEvent$, "skills", "ImportPromptShown");
  },
);

/**
 * The prompt carries this session's token, so only the copy is reported: what
 * was copied stays in the browser and on the clipboard.
 */
export const captureSourceOnboardingPromptCopied$ = command(({ set }): void => {
  set(captureStepEvent$, "skills", "PromptCopied");
});

export const captureSourceOnboardingSlackInstallStarted$ = command(
  ({ set }): void => {
    set(captureStepEvent$, "slack", "SlackInstallStarted");
  },
);

export const captureSourceOnboardingChannelClicked$ = command(
  ({ set }, channel: ChatChannelId, added: boolean): void => {
    set(captureStepEvent$, "slack", "ChannelClicked", { channel, added });
  },
);

/**
 * One `PromptEdited` per run: the funnel asks whether the request was touched
 * before it was started, not how many keystrokes it took.
 */
const internalPromptEdited$ = state(false);

export const captureSourceOnboardingPromptEdited$ = command(
  ({ get, set }, promptLength: number): void => {
    if (get(internalPromptEdited$)) {
      return;
    }
    set(internalPromptEdited$, true);
    set(captureStepEvent$, "ready", "PromptEdited", {
      prompt_edited: true,
      prompt_length: promptLength,
    });
  },
);

export const captureSourceOnboardingStartClicked$ = command(
  ({ get, set }, promptLength: number): void => {
    set(captureStepEvent$, "ready", "StartClicked", {
      prompt_edited: get(internalPromptEdited$),
      prompt_length: promptLength,
    });
  },
);

// A click on a download or copy control cannot establish registration.
export const captureDeveloperSetup$ = command(
  (
    { get, set },
    subscription: OnboardingSubscriptionStatus,
    registered: boolean | "unknown",
  ) => {
    set(captureStepEvent$, "ready", "DeveloperSetup", {
      provider: get(sourcesFirstDraft$).provider ?? "none",
      subscription_status: subscription,
      computer_registered: registered,
    });
  },
);
