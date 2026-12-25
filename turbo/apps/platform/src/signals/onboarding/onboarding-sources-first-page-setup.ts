import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { discardRetiredTaskLink$ } from "../prompt-page/retired-task-link.ts";
import { OnboardingCapabilitiesPage } from "../../views/onboarding-sources-first/onboarding-capabilities-page.tsx";
import { startPasskeyCheck$ } from "./onboarding-passkey.ts";
import { startOnboardingCapabilitiesDiscovery$ } from "./onboarding-capabilities.ts";
import { command, computed, type Command } from "ccstate";
import { createElement, type ComponentType } from "react";
import { OnboardingSkillsPage } from "../../views/onboarding-sources-first/onboarding-import-pages.tsx";
import { OnboardingSlackPage } from "../../views/onboarding-sources-first/onboarding-chat-channels-page.tsx";
import { OnboardingComputerPage } from "../../views/onboarding-sources-first/onboarding-computer-page.tsx";
import { OnboardingReadyPage } from "../../views/onboarding-sources-first/onboarding-ready-page.tsx";
import {
  OnboardingExperiencePage,
  OnboardingIndustryPage,
} from "../../views/onboarding-sources-first/onboarding-setup-pages.tsx";
import { OnboardingSourcesPage } from "../../views/onboarding-sources-first/onboarding-sources-page.tsx";
import { i18n } from "../../i18n/index.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { authenticatedIdentity$ } from "../auth.ts";
import { captureSourceOnboardingStepViewed$ } from "../bootstrap/source-onboarding-telemetry.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { sendAcquisitionEvent$ } from "../acquisition/events.ts";
import { setAgentPhoneConnectDialogOpen$ } from "../okou-page/agentphone.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { watchDiscordConnection$ } from "../okou-page/discord.ts";
import { watchSlackConnection$ } from "../okou-page/slack.ts";
import { watchTeamsConnection$ } from "../okou-page/teams.ts";
import {
  watchTelegramConnection$,
  telegramBots$,
} from "../okou-page/telegram.ts";
import { enterOnboardingPhoneCode$ } from "./onboarding-chat-channels.ts";
import { updatePage$ } from "../react-router.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES, type RoutePath } from "../route-paths.ts";
import { detach, Reason } from "../utils.ts";
import { continueToPromptOrHome$ } from "./onboarding-actions.ts";
import { trySkipOnboarding$ } from "./onboarding-entry.ts";
import {
  setupOnboardingPromptPage$,
  setupOnboardingPrefillPage$,
} from "./onboarding-page-setup.ts";
import { watchOnboardingSkillImport$ } from "./onboarding-skill-import.ts";
import { watchOnboardingRecommendation$ } from "./onboarding-recommendation.ts";
import {
  claimSourcesFirstStartEvent$,
  clearSourcesFirstDraft$,
  restoreSourcesFirstDraft$,
  saveSourcesFirstStep$,
  setSourcesFirstFlow$,
  SOURCES_FIRST_STEP_ROUTES,
  sourcesFirstDraft$,
  sourcesFirstFlow$,
  sourcesFirstSteps$,
  type SourcesFirstStep,
} from "./onboarding-sources-first-state.ts";

interface SourcesFirstPageConfig {
  readonly step: SourcesFirstStep;
  readonly title: () => string;
  readonly Page: ComponentType;
  /**
   * Live subscriptions this step needs, owned by the step's own signal. They
   * start once the step is known to render, so a redirect never leaves one
   * listening behind it.
   */
  readonly watch?: readonly Command<Promise<void>, [AbortSignal]>[];
  /**
   * Finite work the step needs before it is any use, such as opening a
   * session it has to show. Unlike `watch` it is awaited, so the step's own
   * events stay in order behind `StepViewed`; it owns the route's signal, and
   * it reports its own failure rather than keeping the step from opening.
   */
  readonly enter?: Command<Promise<void>, [AbortSignal]>;
}

/** Preserve the prefilled task as the visitor moves between onboarding steps. */
const redirectTo$ = command(
  ({ get, set }, path: RoutePath, developer = false) => {
    const searchParams = new URLSearchParams(get(searchParams$));
    if (developer) {
      searchParams.set("flow", "developer");
    }
    set(detachedNavigateTo$, path, {
      searchParams,
      replace: true,
    });
  },
);

// Home does not carry a flow parameter. An explicit link takes precedence
// over the member's saved plan, and both respect the rollout switch.
const developerOnboarding$ = computed(async (get) => {
  const flow = get(searchParams$).get("flow") ?? get(sourcesFirstDraft$).flow;
  return (
    flow === "developer" &&
    (await get(featureSwitches$))[FeatureSwitchKey.DeveloperOnboarding]
  );
});

function resolveStep({
  step,
  steps,
  developer,
  resume,
  hasProvider,
}: {
  readonly step: SourcesFirstStep;
  readonly steps: readonly SourcesFirstStep[];
  readonly developer: boolean;
  readonly resume: SourcesFirstStep | null;
  readonly hasProvider: boolean;
}): SourcesFirstStep {
  // Only the entry route resumes. Old developer drafts and bookmarks used
  // Skills as the final step, which is now computer setup.
  const requested = step === "industry" && resume ? resume : step;
  if (developer) {
    if (!hasProvider) {
      return "experience";
    }
    if (requested === "skills") {
      return "ready";
    }
  }
  if (steps.includes(requested)) {
    return requested;
  }
  return steps.includes(step) ? step : "experience";
}

function createSourcesFirstPageSetup(
  config: SourcesFirstPageConfig,
): Command<Promise<void>, [AbortSignal, AbortSignal]> {
  return command(async ({ get, set }, signal, rootSignal: AbortSignal) => {
    set(discardRetiredTaskLink$);
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (!status.needsOnboarding) {
      set(clearSourcesFirstDraft$);
      set(continueToPromptOrHome$, get(searchParams$));
      return;
    }
    let resumeStep: SourcesFirstStep | null = null;
    if (status.hasOrg) {
      const { orgId, userId } = await get(authenticatedIdentity$);
      signal.throwIfAborted();
      resumeStep = await set(
        restoreSourcesFirstDraft$,
        { orgId, userId },
        signal,
        rootSignal,
      );
      signal.throwIfAborted();
    }
    const savedDeveloper = get(sourcesFirstFlow$).developer;
    const developer = await get(developerOnboarding$);
    signal.throwIfAborted();
    set(setSourcesFirstFlow$, { isOwner: status.isAdmin, developer });
    if (await set(trySkipOnboarding$, signal)) {
      return;
    }
    signal.throwIfAborted();
    if (status.isAdmin && get(searchParams$).get("prompt")?.trim()) {
      // A later step opened with a prompt, for example a shared
      // `/onboarding/sources?prompt=…`: the entry hands it to the prompt page.
      set(redirectTo$, ROUTES.onboarding);
      return;
    }
    const target = resolveStep({
      step: config.step,
      steps: get(sourcesFirstSteps$),
      developer,
      resume: savedDeveloper === developer ? resumeStep : null,
      hasProvider: get(sourcesFirstDraft$).provider !== null,
    });
    if (target !== config.step) {
      set(redirectTo$, SOURCES_FIRST_STEP_ROUTES[target], developer);
      return;
    }
    // The run started, whichever step this setup ended up on: a guard redirect
    // below, or the way back, still belongs to the same run.
    if (set(claimSourcesFirstStartEvent$)) {
      set(sendAcquisitionEvent$, "onboarding-start");
    }

    if (config.step !== "industry") {
      set(subscribeBuiltinConnectorChanges$, signal);
    }

    if (config.step === "capabilities") {
      set(startOnboardingCapabilitiesDiscovery$, signal);
      set(startPasskeyCheck$, signal);
    }
    // The two plans share the final route, but only the standard plan
    // recommends a task and subscribes to its generation job.
    const page =
      developer && config.step === "ready" ? developerReadyPage() : config;
    set(saveSourcesFirstStep$, config.step);
    set(updatePage$, createElement(page.Page), "none");
    set(updateDocumentTitle$, page.title());
    // One integration's status decides what a step offers, never whether the
    // step opens: a daemon keeps a failing integration out of the flow's way,
    // and the step says what it could not reach.
    for (const watch$ of page.watch ?? []) {
      detach(set(watch$, signal), Reason.Daemon, "onboarding step status");
    }
    await set(hideAppSkeleton$, signal);
    set(captureSourceOnboardingStepViewed$, config.step);
    // The step is on screen first, so its own work is something the person
    // watches happen rather than something they wait through.
    if (page.enter) {
      await set(page.enter, signal);
    }
  });
}

export const setupOnboardingSourcesPage$ = createSourcesFirstPageSetup({
  step: "sources",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.documentTitles.sources;
    });
  },
  Page: OnboardingSourcesPage,
});

const setupOnboardingIndustryEntryPage$ = createSourcesFirstPageSetup({
  step: "industry",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.documentTitles.industry;
    });
  },
  Page: OnboardingIndustryPage,
});

/**
 * `/onboarding` keeps its public path: it opens the source-first flow's first
 * question, unless the visitor brought a prompt of their own to try.
 */
export const setupOnboardingEntryPage$ = command(
  async (
    { get, set },
    signal: AbortSignal,
    rootSignal: AbortSignal,
  ): Promise<void> => {
    const searchParams = get(searchParams$);
    if (searchParams.has("prefill")) {
      await set(setupOnboardingPrefillPage$, signal, rootSignal);
      return;
    }
    set(discardRetiredTaskLink$);
    if (get(searchParams$).get("prompt")?.trim()) {
      const status = await get(onboardingStatus$);
      signal.throwIfAborted();
      if (status.isAdmin) {
        await set(setupOnboardingPromptPage$, signal);
        return;
      }
    }
    await set(setupOnboardingIndustryEntryPage$, signal, rootSignal);
  },
);

/** Existing bookmarks continue after the removed invitation page. */
export const setupOnboardingTeamPage$ = command(({ set }) => {
  set(redirectTo$, ROUTES.onboardingExperience);
});

export const setupOnboardingCapabilitiesPage$ = createSourcesFirstPageSetup({
  step: "capabilities",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.capabilities.title;
    });
  },
  Page: OnboardingCapabilitiesPage,
});

export const setupOnboardingExperiencePage$ = createSourcesFirstPageSetup({
  step: "experience",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.documentTitles.experience;
    });
  },
  Page: OnboardingExperiencePage,
});

export const setupOnboardingSkillsPage$ = createSourcesFirstPageSetup({
  step: "skills",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.documentTitles.skills;
    });
  },
  Page: OnboardingSkillsPage,
  watch: [watchOnboardingSkillImport$],
});

/** Close any prior phone connect dialog before entering the inline step. */
const resetOnboardingAgentPhoneDialog$ = command(({ set }): Promise<void> => {
  set(setAgentPhoneConnectDialogOpen$, false);
  return Promise.resolve();
});

const watchOnboardingTelegram$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    set(watchTelegramConnection$, signal);
    await get(telegramBots$);
    signal.throwIfAborted();
  },
);

export const setupOnboardingSlackPage$ = createSourcesFirstPageSetup({
  step: "slack",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.chatChannels.title;
    });
  },
  Page: OnboardingSlackPage,
  // The install finishes in the provider's own tab, so the step only learns it
  // happened from the realtime change these watchers subscribe to. The phone
  // link also completes outside this tab; the inline QR does not claim success.
  watch: [
    watchSlackConnection$,
    watchTeamsConnection$,
    watchDiscordConnection$,
    resetOnboardingAgentPhoneDialog$,
    watchOnboardingTelegram$,
  ],
  enter: enterOnboardingPhoneCode$,
});

function developerReadyPage(): SourcesFirstPageConfig {
  return {
    step: "ready",
    title: () => {
      return i18n.t(($) => {
        return $.onboarding.sourcesFirst.computer.title;
      });
    },
    Page: OnboardingComputerPage,
  };
}

export const setupOnboardingReadyPage$ = createSourcesFirstPageSetup({
  step: "ready",
  title: () => {
    return i18n.t(($) => {
      return $.onboarding.sourcesFirst.documentTitles.ready;
    });
  },
  Page: OnboardingReadyPage,
  watch: [watchOnboardingRecommendation$],
});
