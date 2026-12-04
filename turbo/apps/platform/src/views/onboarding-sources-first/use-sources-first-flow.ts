import { useGet, useSet } from "ccstate-react";
import {
  captureSourceOnboardingBack$,
  captureSourceOnboardingSkipped$,
} from "../../signals/bootstrap/source-onboarding-telemetry.ts";
import {
  nextSourcesFirstStep,
  previousSourcesFirstStep,
  SOURCES_FIRST_STEP_ROUTES,
  sourcesFirstDraft$,
  sourcesFirstProgress,
  type SourcesFirstDraft,
  type SourcesFirstStep,
} from "../../signals/onboarding/onboarding-sources-first-state.ts";
import { detachedNavigateTo$, searchParams$ } from "../../signals/route.ts";

interface SourcesFirstFlowState {
  readonly draft: SourcesFirstDraft;
  /** 1-based index for the progress bar. */
  readonly currentStep: number;
  readonly totalSteps: number;
  readonly goBack: (() => void) | undefined;
  /** Moves to the next step; the last step's action is its own. */
  readonly goNext: () => void;
  /** The same move, from a step's own Skip or Not now. */
  readonly goSkip: () => void;
  readonly goTo: (step: SourcesFirstStep) => void;
}

/**
 * Shared step arithmetic: which steps this run has, where the current one sits,
 * and where Back and Continue lead.
 */
export function useSourcesFirstFlow(
  step: SourcesFirstStep,
): SourcesFirstFlowState {
  const draft = useGet(sourcesFirstDraft$);
  const navigate = useSet(detachedNavigateTo$);
  const searchParams = useGet(searchParams$);
  const captureBack = useSet(captureSourceOnboardingBack$);
  const captureSkipped = useSet(captureSourceOnboardingSkipped$);
  const previous = previousSourcesFirstStep(step, draft.provider);
  const progress = sourcesFirstProgress(step, draft.provider);

  const goTo = (target: SourcesFirstStep): void => {
    // Keep the Marketing task through the final step.
    navigate(SOURCES_FIRST_STEP_ROUTES[target], {
      searchParams: new URLSearchParams(searchParams),
    });
  };

  const goNext = (): void => {
    const next = nextSourcesFirstStep(step, draft.provider);
    if (next) {
      goTo(next);
    }
  };

  return {
    draft,
    currentStep: progress.current,
    totalSteps: progress.total,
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
    goTo,
  };
}
