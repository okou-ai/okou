import { useGet, useSet } from "ccstate-react";
import {
  captureSourceOnboardingBack$,
  captureSourceOnboardingSkipped$,
} from "../../signals/bootstrap/source-onboarding-telemetry.ts";
import {
  SOURCES_FIRST_STEP_ROUTES,
  sourcesFirstDraft$,
  sourcesFirstFlow$,
  sourcesFirstSteps$,
  type SourcesFirstDraft,
  type SourcesFirstStep,
} from "../../signals/onboarding/onboarding-sources-first-state.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$, searchParams$ } from "../../signals/route.ts";

interface SourcesFirstFlowState {
  readonly draft: SourcesFirstDraft;
  /** 1-based index for the progress bar. */
  readonly currentStep: number;
  readonly totalSteps: number;
  readonly developer: boolean;
  readonly goBack: (() => void) | undefined;
  /** Moves to the next step; the last step's action is its own. */
  readonly goNext: () => void;
  /** The same move, from a step's own Skip or Not now. */
  readonly goSkip: () => void;
}

/**
 * Shared step arithmetic: which steps this run has, where the current one sits,
 * and where Back and Continue lead.
 */
export function useSourcesFirstFlow(
  step: SourcesFirstStep,
  onNext?: () => void,
): SourcesFirstFlowState {
  const draft = useGet(sourcesFirstDraft$);
  const navigate = useSet(detachedNavigateTo$);
  const searchParams = useGet(searchParams$);
  const captureBack = useSet(captureSourceOnboardingBack$);
  const captureSkipped = useSet(captureSourceOnboardingSkipped$);
  const { developer } = useGet(sourcesFirstFlow$);
  const steps = useGet(sourcesFirstSteps$);
  const index = steps.indexOf(step);
  const previous = steps[index - 1];

  const goTo = (target: SourcesFirstStep): void => {
    // Keep the prefilled task through the final step.
    navigate(SOURCES_FIRST_STEP_ROUTES[target], {
      searchParams: new URLSearchParams(searchParams),
    });
  };

  const goNext = (): void => {
    // Continuing and skipping can both open an optional step on this page.
    if (onNext) {
      onNext();
      return;
    }
    const next = steps[index + 1];
    if (next) {
      goTo(next);
    } else if (developer && step === "ready") {
      // Finish through the existing completion and retry page, without a task.
      const mcpConsent = searchParams.get("mcpConsent");
      navigate(ROUTES.onboarding, {
        searchParams: new URLSearchParams({
          flow: "developer",
          skipOnboarding: "true",
          ...(mcpConsent ? { mcpConsent } : {}),
        }),
        replace: true,
      });
    }
  };

  return {
    draft,
    currentStep: index + 1,
    totalSteps: steps.length,
    developer,
    goBack: previous
      ? () => {
          captureBack(step);
          goTo(previous);
        }
      : undefined,
    goNext,
    goSkip: () => {
      captureSkipped(step);
      goNext();
    },
  };
}
