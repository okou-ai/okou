import {
  isClerkRuntimeError,
  isReverificationCancelledError,
} from "@clerk/shared/error";
import { useReverification } from "@clerk/react";
import type { PasskeyResource } from "@clerk/shared/types";
import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { LockKeyhole } from "lucide-react";
import { useTranslation } from "react-i18next";
import { onboardingPasskey$ } from "../../signals/onboarding/onboarding-passkey.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { productIllustration } from "../../lib/product-illustrations.ts";
import { theme$ } from "../../signals/theme.ts";

function isPasskeyDismissal(error: unknown) {
  return (
    isAbortError(error) ||
    (isClerkRuntimeError(error) &&
      (isReverificationCancelledError(error) ||
        error.code === "passkey_registration_cancelled" ||
        error.code === "passkey_operation_aborted"))
  );
}

// Both messages size the same grid cell, so shorter confirmation text
// doesn't move the illustration or resize the action on small screens.
function PasskeyText({
  added,
  prompt,
  confirmation,
}: {
  readonly added: boolean;
  readonly prompt: string;
  readonly confirmation: string;
}) {
  return (
    <span className="grid *:col-start-1 *:row-start-1 *:aria-hidden:pointer-events-none *:aria-hidden:select-none *:aria-hidden:opacity-0">
      <span
        aria-hidden={added}
        className="motion-safe:transition-[opacity,translate] motion-safe:duration-150 motion-safe:ease-in motion-safe:aria-hidden:-translate-y-1"
      >
        {prompt}
      </span>
      <span
        aria-hidden={!added}
        className="motion-safe:transition-[opacity,translate] motion-safe:delay-100 motion-safe:duration-300 motion-safe:ease-out motion-safe:aria-hidden:translate-y-1.5 motion-safe:starting:opacity-0"
      >
        {confirmation}
      </span>
    </span>
  );
}

function PasskeyArtwork({
  added,
  pending,
}: {
  readonly added: boolean;
  readonly pending: boolean;
}) {
  const theme = useGet(theme$);
  const guide = productIllustration("onboarding-passkey-motion", theme);
  const confirmation = productIllustration(
    "onboarding-passkey-added-motion",
    theme,
  );
  const still = productIllustration(
    added ? "onboarding-passkey-added" : "onboarding-passkey",
    theme,
  );
  return (
    <>
      {/* Warm the next animation while the native prompt is open. Changing
          src before it is ready can replay the first frame of the guide. */}
      {pending && (
        <link
          rel="preload"
          as="image"
          href={confirmation.src}
          media="(prefers-reduced-motion: no-preference)"
        />
      )}
      <picture>
        <source media="(prefers-reduced-motion: reduce)" srcSet={still.src} />
        <img
          {...(added ? confirmation : guide)}
          alt=""
          className="w-full max-w-[420px] object-contain max-sm:max-h-[42dvh]"
        />
      </picture>
    </>
  );
}

export function OnboardingPasskeyStep({
  currentStep,
  totalSteps,
}: {
  readonly currentStep: number;
  readonly totalSteps: number;
}) {
  const { t } = useTranslation();
  const mobile = useMobileOnboarding();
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
      title={
        <PasskeyText
          added={added}
          prompt={copy.title}
          confirmation={copy.added}
        />
      }
      description={
        <PasskeyText
          added={added}
          prompt={mobile ? copy.mobileCopy : copy.copy}
          confirmation={copy.addedCopy}
        />
      }
      primaryLabel={primaryLabel}
      onPrimary={start}
      primaryAction={
        <Button
          type="button"
          size="lg"
          className="min-w-[132px] max-sm:w-full"
          aria-label={primaryLabel}
          disabled={added}
          pending={pending && !added}
          onClick={start}
        >
          <PasskeyText
            added={added}
            prompt={copy.setup}
            confirmation={copy.added}
          />
        </Button>
      }
      secondaryAction={
        <Button
          type="button"
          size="lg"
          variant="quiet"
          className="max-sm:px-3 disabled:aria-hidden:opacity-0 motion-safe:transition-[background-color,color,opacity]"
          aria-hidden={added}
          disabled={pending || added}
          onClick={skip}
        >
          {copy.later}
        </Button>
      }
      onBack={pending ? undefined : back}
    >
      <div className="mx-auto flex w-full max-w-[520px] flex-col items-center gap-3 max-sm:my-auto">
        <PasskeyArtwork added={added} pending={pending} />
        <p className="flex items-center justify-center gap-2 text-center text-sm text-muted-foreground">
          <LockKeyhole size={14} className="shrink-0" aria-hidden="true" />
          {copy.privacy}
        </p>
        <span role="status" className="sr-only">
          {added ? copy.added : null}
        </span>
        {setup.state === "hasError" && !isPasskeyDismissal(setup.error) && (
          <p
            role="alert"
            className="text-center text-sm text-destructive motion-safe:transition-opacity motion-safe:duration-200 motion-safe:starting:opacity-0"
          >
            {copy.error}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}
