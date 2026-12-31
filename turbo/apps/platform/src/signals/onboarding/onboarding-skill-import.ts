import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { command } from "ccstate";
import {
  captureSourceOnboardingImportPromptShown$,
  captureSourceOnboardingSkipped$,
  captureSourceOnboardingPromptCopied$,
} from "../bootstrap/source-onboarding-telemetry.ts";
import { createSkillImportSignals } from "../skill-import/skill-import.ts";
import {
  sourcesFirstDraft$,
  sourcesFirstSteps$,
  SOURCES_FIRST_STEP_ROUTES,
  updateSourcesFirstDraft$,
  sourcesFirstUi$,
  updateSourcesFirstUi$,
} from "./onboarding-sources-first-state.ts";

export const onboardingSkillImport = createSkillImportSignals(
  captureSourceOnboardingPromptCopied$,
);

export const watchOnboardingSkillImport$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { provider, skillImportKey } = get(sourcesFirstDraft$);
    if (!provider) {
      return;
    }
    await set(onboardingSkillImport.start$, provider, skillImportKey, signal);
    signal.throwIfAborted();
    if (
      get(onboardingSkillImport.session$) &&
      (!window.matchMedia("(width < 640px)").matches ||
        get(sourcesFirstUi$).importPromptShown)
    ) {
      set(captureSourceOnboardingImportPromptShown$);
    }
  },
);
export const showOnboardingImportPrompt$ = command(
  ({ set }, shown: boolean) => {
    set(updateSourcesFirstUi$, { importPromptShown: shown });
    if (shown) {
      set(captureSourceOnboardingImportPromptShown$);
    }
  },
);

export const advanceFromSkills$ = command(
  async (
    { get, set },
    skip: boolean,
    resultsReady: boolean,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    // Not now must keep working when the list request has failed or is pending.
    const results = resultsReady ? get(onboardingSkillImport.imported$) : null;
    const imported = results && (await results).length > 0;
    signal.throwIfAborted();
    if (
      (results && results !== get(onboardingSkillImport.imported$)) ||
      (!imported && !skip)
    ) {
      return;
    }
    const steps = get(sourcesFirstSteps$);
    const index = steps.indexOf("skills");
    const next = steps[index + 1];
    if (index === -1 || !next) {
      return;
    }
    set(updateSourcesFirstDraft$, {
      skillImportOutcome: imported ? "imported" : "skipped",
    });
    if (skip) {
      set(captureSourceOnboardingSkipped$, "skills");
    }
    set(detachedNavigateTo$, SOURCES_FIRST_STEP_ROUTES[next], {
      searchParams: new URLSearchParams(get(searchParams$)),
    });
  },
);
