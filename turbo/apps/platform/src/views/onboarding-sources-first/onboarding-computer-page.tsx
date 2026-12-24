import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check } from "lucide-react";
import { cn, surfaceVariants } from "@okouai/ui";
import { captureDeveloperSetup$ } from "../../signals/bootstrap/source-onboarding-telemetry.ts";
import { onboardingComputer$ } from "../../signals/onboarding/onboarding-computer.ts";
import { onboardingSubscriptionStatus$ } from "../../signals/onboarding/onboarding-subscription-connect.ts";
import { mountRemoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { ComputerInstallOptions } from "../okou-page/computer-use-download-dialog.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { useSourcesFirstFlow } from "./use-sources-first-flow.ts";

export function OnboardingComputerPage() {
  const { t } = useTranslation();
  const flow = useSourcesFirstFlow("ready");
  const mount = useSet(mountRemoteDeviceDirectory$);
  const computer = useLoadable(onboardingComputer$);
  const device = computer.state === "hasData" ? computer.data : undefined;
  const subscription = useLoadable(onboardingSubscriptionStatus$);
  const capture = useSet(captureDeveloperSetup$);
  return (
    <OnboardingStepLayout
      currentStep={flow.currentStep}
      totalSteps={flow.totalSteps}
      showProgress={false}
      title={t(($) => {
        return $.onboarding.sourcesFirst.computer.title;
      })}
      description={t(($) => {
        return device
          ? $.onboarding.sourcesFirst.computer.hint
          : $.onboarding.sourcesFirst.computer.copy;
      })}
      primaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.continue;
      })}
      onPrimary={() => {
        capture(
          subscription.state === "hasData" ? subscription.data : "unconfirmed",
          computer.state === "hasData" ? Boolean(device) : "unknown",
        );
        flow.goNext();
      }}
      onBack={flow.goBack}
    >
      <div
        ref={mount}
        className="mx-auto flex w-full max-w-[560px] flex-col gap-4"
      >
        {device ? (
          <div
            role="status"
            className={cn(
              surfaceVariants(),
              "flex items-center gap-3 border-primary p-4",
            )}
          >
            <span
              className="flex size-6 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground"
              aria-hidden="true"
            >
              <Check size={14} />
            </span>
            <span className="min-w-0 text-sm font-medium text-foreground wrap-anywhere">
              {t(
                ($) => {
                  return $.onboarding.sourcesFirst.computer.registered;
                },
                { name: device.displayName },
              )}
            </span>
          </div>
        ) : null}
        <div className={cn(surfaceVariants(), "p-5 sm:p-6")}>
          <ComputerInstallOptions />
        </div>
      </div>
    </OnboardingStepLayout>
  );
}
