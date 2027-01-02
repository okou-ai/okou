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
import { selectOnboardingRole$ } from "../../signals/onboarding/developer-guide.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$, searchParams$ } from "../../signals/route.ts";

interface SourcesFirstFlowState {
  readonly draft: SourcesFirstDraft;
  /** 1-based index for the progress bar. */
  readonly currentStep: number;
  readonly totalSteps: number;
  readonly developer: boolean;
  /** Work or Builder was asked first, and the industry shares the tools step. */
  readonly roleFirst: boolean;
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
  const { developer, roleFirst } = useGet(sourcesFirstFlow$);
  const steps = useGet(sourcesFirstSteps$);
  const index = steps.indexOf(step);
  const previous = steps[index - 1];
  const chooseRole = useSet(selectOnboardingRole$);
  const before = roleFirst ? 1 : 0;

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
      navigate(ROUTES.onboarding, {
        searchParams: new URLSearchParams({
          flow: "developer",
          skipOnboarding: "true",
        }),
        replace: true,
      });
    }
  };

  const goBackTo = (target: () => void) => {
    return () => {
      captureBack(step);
      target();
    };
  };

  return {
    draft,
    currentStep: index + 1 + before,
    totalSteps: steps.length + before,
    developer,
    roleFirst,
    goBack: previous
      ? goBackTo(() => {
          goTo(previous);
        })
      : roleFirst
        ? goBackTo(() => {
            chooseRole("choose");
          })
        : undefined,
    goNext,
    goSkip: () => {
      captureSkipped(step);
      goNext();
    },
  };
}
