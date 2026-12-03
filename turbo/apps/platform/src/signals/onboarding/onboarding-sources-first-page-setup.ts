import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { resolvePlatformEnvironment } from "../../lib/platform-host.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { OnboardingCapabilitiesPage } from "../../views/onboarding-sources-first/onboarding-capabilities-page.tsx";
import { startOnboardingCapabilitiesDiscovery$ } from "./onboarding-capabilities.ts";
import { command, type Command } from "ccstate";
import { createElement, type ComponentType } from "react";
import { OnboardingSkillsPage } from "../../views/onboarding-sources-first/onboarding-import-pages.tsx";
import { OnboardingSlackPage } from "../../views/onboarding-sources-first/onboarding-chat-channels-page.tsx";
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
import { sendEvent$ } from "../marketing/events.ts";
import {
  setAgentPhoneConnectDialogOpen$,
  watchAgentPhoneConnection$,
} from "../okou-page/agentphone.ts";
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
import { forwardOnboardedVisitor$ } from "./onboarding-actions.ts";
import { trySkipOnboarding$ } from "./onboarding-entry.ts";
import { setupPrefillReview$ } from "./prefill-review.ts";
import { setupOnboardingPromptPage$ } from "./onboarding-page-setup.ts";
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
  sourcesFirstSteps,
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

/** Preserve a hash handoff's task for every member; legacy prompt links keep their admin-only flow. */
function hasPromptHandoff(
  searchParams: URLSearchParams,
  status: { readonly isAdmin: boolean },
): boolean {
  return (
    Boolean(searchParams.get("handoff")) ||
    (Boolean(searchParams.get("prompt")?.trim()) && status.isAdmin)
  );
}

/**
 * A redirect inside the flow keeps the query it arrived with: the Marketing
 * `prompt` handoff and a `redeemCode` have to survive until the last step
 * completes onboarding and opens the first request.
 */
const redirectTo$ = command(({ get, set }, path: RoutePath) => {
  set(detachedNavigateTo$, path, {
    searchParams: new URLSearchParams(get(searchParams$)),
    replace: true,
  });
});

function createSourcesFirstPageSetup(
  config: SourcesFirstPageConfig,
): Command<Promise<void>, [AbortSignal]> {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    let resumeStep: SourcesFirstStep | null = null;
    if (status.hasOrg) {
      const { orgId, userId } = await get(authenticatedIdentity$);
      signal.throwIfAborted();
      resumeStep = await set(
        restoreSourcesFirstDraft$,
        { orgId, userId },
        status.needsOnboarding,
        signal,
      );
    }
    if (!status.needsOnboarding) {
      set(clearSourcesFirstDraft$);
      await set(forwardOnboardedVisitor$, status.isAdmin, signal);
      return;
    }
    if (await set(trySkipOnboarding$, signal)) {
      return;
    }
    if (hasPromptHandoff(get(searchParams$), status)) {
      // A later step opened with a prompt, for example a shared
      // `/onboarding/sources?prompt=…`: the entry hands it to the prompt page.
      set(redirectTo$, ROUTES.onboarding);
      return;
    }
    if (
      config.step === "industry" &&
      resumeStep !== null &&
      resumeStep !== "industry"
    ) {
      set(redirectTo$, SOURCES_FIRST_STEP_ROUTES[resumeStep]);
      return;
    }
    // The run started, whichever step this setup ended up on: a guard redirect
    // below, or the way back, still belongs to the same run.
    if (set(claimSourcesFirstStartEvent$)) {
      set(sendEvent$, "onboarding-start");
    }

    // Retain the role for funnel telemetry.
    const flow = status.isAdmin ? "owner" : "member";
    set(setSourcesFirstFlow$, flow);

    if (config.step !== "industry") {
      set(subscribeBuiltinConnectorChanges$, signal);
    }

    const draft = get(sourcesFirstDraft$);
    if (!sourcesFirstSteps(draft.provider).includes(config.step)) {
      // The optional skills step requires a selected subscription provider.
      set(redirectTo$, ROUTES.onboardingExperience);
      return;
    }

    if (config.step === "capabilities") {
      set(startOnboardingCapabilitiesDiscovery$, signal);
    }
    set(saveSourcesFirstStep$, config.step);
    set(updatePage$, createElement(config.Page), "none");
    set(updateDocumentTitle$, config.title());
    // One integration's status decides what a step offers, never whether the
    // step opens: a daemon keeps a failing integration out of the flow's way,
    // and the step says what it could not reach.
    for (const watch$ of config.watch ?? []) {
      detach(set(watch$, signal), Reason.Daemon, "onboarding step status");
    }
    await set(hideAppSkeleton$, signal);
    set(captureSourceOnboardingStepViewed$, config.step);
    // The step is on screen first, so its own work is something the person
    // watches happen rather than something they wait through.
    if (config.enter) {
      await set(config.enter, signal);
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
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const searchParams = get(searchParams$);
    if (searchParams.has("prefill")) {
      if (resolvePlatformEnvironment() === "production") {
        const features = await get(featureSwitches$);
        signal.throwIfAborted();
        if (!features[FeatureSwitchKey.MarketingPrefill]) {
          const params = new URLSearchParams();
          const redeemCode = searchParams.get("redeemCode");
          if (redeemCode) {
            params.set("redeemCode", redeemCode);
          }
          set(detachedNavigateTo$, ROUTES.onboarding, {
            searchParams: params,
            replace: true,
          });
          return;
        }
      }
      await set(setupPrefillReview$, signal);
      return;
    }
    if (searchParams.get("handoff") || searchParams.get("prompt")?.trim()) {
      const status = await get(onboardingStatus$);
      signal.throwIfAborted();
      if (hasPromptHandoff(searchParams, status)) {
        await set(setupOnboardingPromptPage$, signal);
        return;
      }
    }
    await set(setupOnboardingIndustryEntryPage$, signal);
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

/** Keep the inline phone connection current while this step is open. */
const watchOnboardingAgentPhone$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    set(setAgentPhoneConnectDialogOpen$, false);
    await set(watchAgentPhoneConnection$, signal);
  },
);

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
    watchOnboardingAgentPhone$,
    watchOnboardingTelegram$,
  ],
  enter: enterOnboardingPhoneCode$,
});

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
