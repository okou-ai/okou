import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check, Laptop } from "lucide-react";
import { cn, surfaceVariants } from "@okouai/ui";
import type { DesktopComputer } from "../../lib/desktop-chat.ts";
import { captureDeveloperSetup$ } from "../../signals/bootstrap/source-onboarding-telemetry.ts";
import { thisMac$ } from "../../signals/desktop-computer.ts";
import { onboardingComputer$ } from "../../signals/onboarding/onboarding-computer.ts";
import { onboardingSubscriptionStatus$ } from "../../signals/onboarding/onboarding-subscription-connect.ts";
import { ComputerInstallOptions } from "../okou-page/computer-use-download-dialog.tsx";
import {
  SettingsGroup,
  SettingsRow,
} from "../okou-page/components/settings/settings-list.tsx";
import { MacStatusText } from "../okou-page/components/settings/sections/this-mac-section.tsx";
import { MacSetupButton } from "../okou-page/mac-setup-button.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { useSourcesFirstFlow } from "./use-sources-first-flow.ts";

function MacSetup({ mac }: { readonly mac: DesktopComputer }) {
  return (
    <SettingsGroup>
      <SettingsRow
        below
        icon={Laptop}
        title={<span className="wrap-anywhere">{mac.name}</span>}
        description={
          <span role="status">
            <MacStatusText mac={mac} />
          </span>
        }
      >
        <MacSetupButton />
      </SettingsRow>
    </SettingsGroup>
  );
}

export function OnboardingComputerPage() {
  const { t } = useTranslation();
  const flow = useSourcesFirstFlow("ready");
  const mac = useGet(thisMac$);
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
        return window.okouDesktop || device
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
      <div className="mx-auto w-full max-w-[560px]">
        {window.okouDesktop ? (
          mac ? (
            <MacSetup mac={mac} />
          ) : (
            <p role="status" className="text-sm text-muted-foreground">
              {t(($) => {
                return mac === null
                  ? $.thisMac.connecting
                  : $.thisMac.description;
              })}
            </p>
          )
        ) : (
          <div className={cn(surfaceVariants(), "overflow-hidden")}>
            {device ? (
              <div
                role="status"
                className="flex items-center gap-2.5 border-b border-divider bg-muted/50 px-5 py-3.5 text-sm font-medium text-foreground sm:px-6"
              >
                <Check
                  size={16}
                  aria-hidden="true"
                  className="shrink-0 text-emerald-600"
                />
                <span className="min-w-0 wrap-anywhere">
                  {t(
                    ($) => {
                      return $.onboarding.sourcesFirst.computer.registered;
                    },
                    { name: device.displayName },
                  )}
                </span>
              </div>
            ) : null}
            <div className="p-5 sm:p-6">
              <ComputerInstallOptions />
            </div>
          </div>
        )}
      </div>
    </OnboardingStepLayout>
  );
}
