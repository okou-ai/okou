import { useReverification } from "@clerk/react";
import type { PasskeyResource } from "@clerk/shared/types";
import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { LockKeyhole } from "lucide-react";
import { useTranslation } from "react-i18next";
import { onboardingPasskey$ } from "../../signals/onboarding/onboarding-passkey.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";

const GUIDE =
  "https://static.okou.io/web/assets/onboarding/passkey-guide-2a418bd7.webp";
const GUIDE_STILL =
  "https://static.okou.io/web/assets/onboarding/passkey-guide-still-466d3931.webp";
const SUCCESS =
  "https://static.okou.io/web/assets/onboarding/passkey-success-e9481551.webp";
const SUCCESS_STILL =
  "https://static.okou.io/web/assets/onboarding/passkey-success-still-d5cb2f90.webp";

export function OnboardingPasskeyStep({
  currentStep,
  totalSteps,
}: {
  readonly currentStep: number;
  readonly totalSteps: number;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const passkey = useGet(onboardingPasskey$);
  const added = useGet(passkey.stage$) === "added";
  const skip = useSet(passkey.skip$);
  const back = useSet(passkey.back$);
  const [setup, register] = useLoadableSet(passkey.register$);
  const create = useReverification((start: () => Promise<PasskeyResource>) => {
    return start();
  });
  const pending = setup.state === "loading";
  const copy = t(
    ($) => {
      return $.onboarding.sourcesFirst.passkey;
    },
    { returnObjects: true },
  );

  const start = () => {
    detach(register(create, pageSignal), Reason.DomCallback);
  };
  const primaryLabel = added ? copy.added : copy.setup;

  return (
    <OnboardingStepLayout
      currentStep={currentStep}
      totalSteps={totalSteps}
      title={added ? copy.added : copy.title}
      description={added ? copy.addedCopy : copy.copy}
      mobileDescription={added ? copy.addedCopy : copy.mobileCopy}
      primaryLabel={primaryLabel}
      onPrimary={start}
      primaryAction={
        <Button
          type="button"
          size="lg"
          className="min-w-[132px] bg-foreground text-background hover:bg-foreground/90 active:bg-foreground/80 max-sm:w-full"
          disabled={added}
          pending={pending && !added}
          onClick={start}
        >
          {primaryLabel}
        </Button>
      }
      secondaryLabel={copy.later}
      onSecondary={added ? undefined : skip}
      secondaryDisabled={pending}
      onBack={pending ? undefined : back}
    >
      <div className="mx-auto flex w-full max-w-[520px] flex-col items-center gap-3 max-sm:my-auto">
        <picture>
          <source
            media="(prefers-reduced-motion: reduce)"
            srcSet={added ? SUCCESS_STILL : GUIDE_STILL}
          />
          <img
            src={added ? SUCCESS : GUIDE}
            width={768}
            height={576}
            alt=""
            className="w-full object-contain max-sm:max-h-[42dvh]"
          />
        </picture>
        <p className="flex items-center justify-center gap-2 text-center text-sm text-muted-foreground">
          <LockKeyhole size={14} className="shrink-0" aria-hidden="true" />
          {copy.privacy}
        </p>
        {added && (
          <span role="status" className="sr-only">
            {copy.added}
          </span>
        )}
        {setup.state === "hasError" && (
          <p role="alert" className="text-center text-sm text-destructive">
            {copy.error}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}
