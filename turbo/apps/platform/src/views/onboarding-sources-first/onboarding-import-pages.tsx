import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  onboardingSkillImport,
  advanceFromSkills$,
  showOnboardingImportPrompt$,
} from "../../signals/onboarding/onboarding-skill-import.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { useSourcesFirstFlow } from "./use-sources-first-flow.ts";
import {
  SkillImportResults,
  SkillImportPanel,
  SkillImportCopyButton,
} from "../skill-import/skill-import-panel.tsx";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";
import { sourcesFirstUi$ } from "../../signals/onboarding/onboarding-sources-first-state.ts";

function useLeaveSkills(resultsReady: boolean) {
  const advance = useSet(advanceFromSkills$);
  const signal = useViewSignal();
  return (skip: boolean) => {
    detach(advance(skip, resultsReady, signal), Reason.DomCallback);
  };
}

export function OnboardingSkillsPage() {
  const { t } = useTranslation();
  const mobile = useMobileOnboarding();
  const ui = useGet(sourcesFirstUi$);
  const showPrompt = useSet(showOnboardingImportPrompt$);
  const flow = useSourcesFirstFlow("skills");
  const signals = onboardingSkillImport;
  const results = useLoadable(signals.imported$);
  const leaveSkills = useLeaveSkills(results.state === "hasData");
  const session = useGet(signals.session$);
  const provider = flow.draft.provider;
  const providerName =
    provider === "codex"
      ? t(($) => {
          return $.onboarding.sourcesFirst.subscription.codex;
        })
      : provider === "claudeCode"
        ? t(($) => {
            return $.onboarding.sourcesFirst.subscription.claudeCode;
          })
        : null;

  if (provider === null || providerName === null) {
    return null;
  }
  const imported = results.state === "hasData" && results.data.length > 0;

  return (
    <OnboardingStepLayout
      currentStep={flow.currentStep}
      totalSteps={flow.totalSteps}
      title={
        imported
          ? t(($) => {
              return $.onboarding.sourcesFirst.skills.importedTitle;
            })
          : t(($) => {
              return $.onboarding.sourcesFirst.skills.title;
            })
      }
      description={t(
        ($) => {
          return $.onboarding.sourcesFirst.skills.copy;
        },
        { provider: providerName },
      )}
      mobileTitle={
        imported
          ? t(($) => {
              return $.onboarding.sourcesFirst.skills.importedTitle;
            })
          : t(($) => {
              return $.onboarding.sourcesFirst.mobile.skillsTitle;
            })
      }
      mobileDescription={
        imported
          ? ""
          : t(
              ($) => {
                return $.onboarding.sourcesFirst.mobile.skillsCopy;
              },
              {
                provider: providerName,
              },
            )
      }
      primaryAction={
        mobile && !imported ? (
          <SkillImportCopyButton
            key={session?.id ?? "preparing"}
            copyPrompt$={signals.copyPrompt$}
            disabled={!session}
            primary
            showPending
            size="lg"
            label={t(($) => {
              return $.onboarding.sourcesFirst.mobile.copyImportPrompt;
            })}
            className="w-full"
          />
        ) : undefined
      }
      primaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.continue;
      })}
      // Continue waits for an imported skill; Not now leaves without one.
      onPrimary={() => {
        leaveSkills(false);
      }}
      primaryDisabled={!imported}
      secondaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.notNow;
      })}
      onSecondary={() => {
        leaveSkills(true);
      }}
      onBack={flow.goBack}
    >
      <div className="mx-auto flex w-full max-w-[600px] flex-col gap-6 max-sm:gap-4">
        <SkillImportPanel
          signals={signals}
          provider={provider}
          providerName={providerName}
          compact={mobile}
          promptToggle={
            mobile
              ? {
                  shown: ui.importPromptShown,
                  setShown: showPrompt,
                }
              : undefined
          }
        />
        {session && (
          <SkillImportResults
            signals={signals}
            compact={mobile}
            importedCopy={t(($) => {
              return $.onboarding.sourcesFirst.skills.importedCopy;
            })}
          />
        )}
      </div>
    </OnboardingStepLayout>
  );
}
