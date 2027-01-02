import type { ReactNode } from "react";
import { useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Toggle, ToggleGroup } from "@okouai/ui";
import {
  ONBOARDING_INDUSTRY_IDS,
  type OnboardingIndustry,
} from "@okouai/core/onboarding-industry";
import { selectSourcesFirstIndustry$ } from "../../signals/onboarding/onboarding-actions.ts";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";

/** People who write software have the Builder path, so Work leaves it out. */
const WORK_INDUSTRIES = ONBOARDING_INDUSTRY_IDS.filter((id) => {
  return id !== "software";
});

/**
 * What someone does, then the tools that go with it. The tools hold their
 * place before the answer, so choosing one does not move the question.
 */
export function OnboardingWorkTools({
  industry,
  children,
}: {
  readonly industry: OnboardingIndustry | null;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const mobile = useMobileOnboarding();
  const select = useSet(selectSourcesFirstIndustry$);
  const question = t(($) => {
    return $.onboarding.sourcesFirst.work.question;
  });
  return (
    <div className="grid gap-8 max-sm:gap-6">
      <section className="grid gap-3">
        {/* On a phone the step's own title asks this. */}
        {mobile ? null : (
          <h2 className="text-base leading-6 font-medium">{question}</h2>
        )}
        <ToggleGroup<OnboardingIndustry>
          aria-label={question}
          value={industry ? [industry] : []}
          className="grid grid-cols-2 items-stretch gap-2 sm:gap-x-3"
          onValueChange={(values) => {
            // Pressing the chosen answer again keeps it.
            const next = values[0];
            if (next) {
              select(next);
            }
          }}
        >
          {WORK_INDUSTRIES.map((id) => {
            return (
              <Toggle
                key={id}
                value={id}
                className="h-auto min-h-10 min-w-0 justify-start rounded-surface-compact px-4 py-2 text-left text-sm leading-5 whitespace-normal max-sm:min-h-11 max-sm:px-3"
              >
                <span className="min-w-0 hyphens-auto wrap-anywhere">
                  {t(($) => {
                    return mobile
                      ? $.onboarding.sourcesFirst.industries[id].mobileName
                      : $.onboarding.sourcesFirst.industries[id].name;
                  })}
                </span>
              </Toggle>
            );
          })}
        </ToggleGroup>
      </section>
      <section className="grid gap-3">
        <h2 className="text-base leading-6 font-medium">
          {t(($) => {
            return $.onboarding.sourcesFirst.work.tools;
          })}
        </h2>
        {industry ? (
          children
        ) : (
          <p className="grid min-h-48 place-items-center rounded-surface bg-muted/60 p-6 text-center text-sm text-muted-foreground max-sm:min-h-40">
            {t(($) => {
              return $.onboarding.sourcesFirst.work.empty;
            })}
          </p>
        )}
      </section>
    </div>
  );
}
