import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check } from "lucide-react";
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
      <div ref={mount} className="mx-auto w-full max-w-lg">
        {device ? (
          <div
            role="status"
            className="flex items-center gap-2 rounded-xl bg-muted p-4"
          >
            <Check size={18} aria-hidden className="shrink-0" />
            <span className="wrap-anywhere">
              {t(
                ($) => {
                  return $.onboarding.sourcesFirst.computer.registered;
                },
                { name: device.displayName },
              )}
            </span>
          </div>
        ) : (
          <ComputerInstallOptions />
        )}
      </div>
    </OnboardingStepLayout>
  );
}
