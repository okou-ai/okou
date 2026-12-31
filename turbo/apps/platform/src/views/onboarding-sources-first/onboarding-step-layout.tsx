import { PersonalSubscriptionDialogs } from "../okou-page/subscription-linking.tsx";
import type { ReactNode } from "react";
import { Button, cn, IconButton } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronLeft } from "lucide-react";
import { useTranslation } from "react-i18next";
import { AccountDropdown } from "../okou-page/sidebar-account";
import { OrgSwitcherCompact } from "../okou-page/org-switcher.tsx";
import { SettingsDialogMount } from "../okou-page/components/settings/settings-dialog.tsx";
import { handleAccountAction$ } from "../../signals/okou-page/nav.ts";
import {
  canSkipPreviewOnboarding$,
  skipPreviewOnboarding$,
} from "../../signals/onboarding/onboarding-actions.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";

/** One track that fills with the flow, rather than a segment per step. */
function OnboardingStepProgress({
  current,
  total,
}: {
  readonly current: number;
  readonly total: number;
}) {
  const { t } = useTranslation();

  return (
    <div
      className="h-1.5 w-full overflow-hidden rounded-full bg-foreground/10"
      role="progressbar"
      aria-valuenow={current}
      aria-valuemin={1}
      aria-valuemax={total}
      aria-label={t(
        ($) => {
          return $.onboarding.common.stepProgress;
        },
        { current, total },
      )}
    >
      <span
        data-testid="onboarding-progress-fill"
        className="block h-full rounded-full bg-foreground transition-[width] duration-300"
        style={{ width: `${String((current / total) * 100)}%` }}
      />
    </div>
  );
}

function OnboardingAccount() {
  const onAccountAction = useSet(handleAccountAction$);
  return <AccountDropdown onAccountAction={onAccountAction} />;
}

function OnboardingTrustPoints({
  points,
}: {
  readonly points?: readonly string[];
}) {
  if (!points || points.length === 0) {
    return null;
  }

  return (
    <div className="mt-6 space-y-3">
      {points.map((point) => {
        return (
          <p
            key={point}
            className="text-base leading-[1.7] text-muted-foreground"
          >
            {point}
          </p>
        );
      })}
    </div>
  );
}

/** The step's left column: what it asks, and why it is worth answering. */
function OnboardingStepExplanation({
  guide,
  title,
  description,
  mobileTitle,
  mobileDescription,
  trustPoints,
  footnote,
  supplement,
  illustration,
}: {
  readonly guide: boolean;
  readonly title: ReactNode;
  readonly description: ReactNode;
  readonly mobileTitle?: string;
  readonly mobileDescription?: string;
  readonly trustPoints?: readonly string[];
  readonly footnote?: ReactNode;
  readonly supplement?: ReactNode;
  readonly illustration?: ReactNode;
}) {
  const mobile = useMobileOnboarding();
  const body = mobile ? (mobileDescription ?? description) : description;
  const intro = (
    <>
      <h1
        className={cn(
          illustration ? "mt-8" : "mt-12",
          "text-[30px] max-sm:mt-2 max-sm:text-2xl font-semibold leading-[1.16] tracking-[-0.02em] lg:text-[34px]",
          guide && "text-balance",
        )}
      >
        {mobile ? (mobileTitle ?? title) : title}
      </h1>
      {body ? (
        <p className="mt-5 text-base leading-[1.7] text-muted-foreground max-sm:mt-2 max-sm:text-sm max-sm:leading-6">
          {body}
        </p>
      ) : null}
    </>
  );
  return (
    <>
      {guide ? (
        <div className="flex min-h-36 flex-col max-[360px]:min-h-44 lg:min-h-54 xl:min-h-48">
          {intro}
        </div>
      ) : (
        intro
      )}
      {illustration}
      {mobile ? null : <OnboardingTrustPoints points={trustPoints} />}
      {!mobile && footnote ? (
        <p
          className={`${illustration ? "mt-2" : "mt-4"} text-base leading-[1.7] text-muted-foreground`}
        >
          {footnote}
        </p>
      ) : null}
      {mobile ? null : supplement}
    </>
  );
}

/**
 * A phone's navigation bar: the way back, how far along the flow is, and the
 * way past the step, where a native app keeps them. It stays pinned while the
 * step scrolls beneath it.
 */
function OnboardingStepTopBar({
  progress,
  secondaryAction,
  secondaryLabel,
  onSecondary,
  secondaryDisabled,
  secondaryBusy,
  onBack,
}: {
  readonly progress: ReactNode;
  readonly secondaryAction?: ReactNode;
  readonly secondaryLabel?: string;
  readonly onSecondary?: () => void;
  readonly secondaryDisabled: boolean;
  readonly secondaryBusy: boolean;
  readonly onBack?: () => void;
}) {
  const { t } = useTranslation();

  if (
    !progress &&
    !onBack &&
    !secondaryAction &&
    !(secondaryLabel && onSecondary)
  ) {
    return null;
  }

  return (
    <div className="sticky top-0 z-10 flex h-14 shrink-0 items-center gap-2 bg-background px-2 sm:hidden">
      {onBack ? (
        <IconButton
          type="button"
          aria-label={t(($) => {
            return $.onboarding.sourcesFirst.common.back;
          })}
          onClick={onBack}
        >
          <ChevronLeft size={20} aria-hidden="true" />
        </IconButton>
      ) : (
        <span className="size-9 shrink-0" />
      )}
      <div className="min-w-0 flex-1 px-1">{progress}</div>
      {secondaryAction ??
        (secondaryLabel && onSecondary ? (
          <Button
            type="button"
            size="lg"
            variant="quiet"
            className="px-3"
            onClick={onSecondary}
            disabled={secondaryDisabled}
            aria-busy={secondaryBusy}
          >
            {secondaryLabel}
          </Button>
        ) : (
          <span className="size-10 shrink-0" />
        ))}
    </div>
  );
}

/**
 * The step's way on. On a phone, Back and the secondary live in the top bar,
 * so the bar keeps only the primary: full width, pinned above the home
 * indicator while the step scrolls.
 */
function OnboardingStepActions({
  guide,
  primaryAction,
  primaryLabel,
  primaryVariant = "default",
  onPrimary,
  primaryDisabled,
  primaryBusy,
  secondaryAction,
  secondaryLabel,
  onSecondary,
  secondaryDisabled,
  secondaryBusy,
  onBack,
}: {
  readonly guide: boolean;
  readonly primaryAction?: ReactNode;
  readonly primaryLabel: ReactNode;
  readonly primaryVariant?: "default" | "neutral";
  readonly onPrimary: () => void;
  readonly primaryDisabled: boolean;
  readonly primaryBusy: boolean;
  readonly secondaryAction?: ReactNode;
  readonly secondaryLabel?: string;
  readonly onSecondary?: () => void;
  readonly secondaryDisabled: boolean;
  readonly secondaryBusy: boolean;
  readonly onBack?: () => void;
}) {
  const { t } = useTranslation();

  if (
    primaryAction === false &&
    !onBack &&
    !secondaryAction &&
    !secondaryLabel
  ) {
    return null;
  }
  return (
    <div
      className={cn(
        "shrink-0 border-t border-border/60 px-6 py-4 max-sm:sticky max-sm:bottom-0 max-sm:z-10 max-sm:bg-background max-sm:px-4 max-sm:py-3 lg:px-8",
        // Reserve the body's scrollbar gutter so the buttons meet the card edges.
        guide && "max-sm:px-5 sm:overflow-hidden sm:[scrollbar-gutter:stable]",
        primaryAction === false && "max-sm:hidden",
      )}
    >
      <div
        className={cn(
          "flex flex-wrap items-center justify-between gap-3",
          guide && "mx-auto w-full max-w-[640px]",
        )}
      >
        {onBack ? (
          <Button
            type="button"
            size="lg"
            variant="ghost"
            onClick={onBack}
            className={cn("max-sm:hidden", guide && "lg:-ml-6")}
          >
            {t(($) => {
              return $.onboarding.sourcesFirst.common.back;
            })}
          </Button>
        ) : (
          <span className="max-sm:hidden" />
        )}
        {/* Keep the guide's exit beside Back even when there is no next button. */}
        <div
          className={cn(
            "flex min-w-0 flex-wrap items-center gap-2",
            guide ? "flex-1" : "justify-end max-sm:flex-1",
          )}
        >
          {secondaryAction ? (
            <div className="max-sm:hidden">{secondaryAction}</div>
          ) : secondaryLabel && onSecondary ? (
            <Button
              type="button"
              size="lg"
              variant="quiet"
              onClick={onSecondary}
              disabled={secondaryDisabled}
              aria-busy={secondaryBusy}
              className="max-sm:hidden"
            >
              {secondaryLabel}
            </Button>
          ) : null}
          {primaryAction ?? (
            <Button
              type="button"
              size="lg"
              variant={primaryVariant}
              onClick={onPrimary}
              disabled={primaryDisabled}
              pending={primaryBusy}
              className={cn(
                "h-auto min-h-10 min-w-[132px] max-w-full py-2 whitespace-normal max-sm:w-full",
                guide && "sm:ml-auto",
              )}
            >
              {primaryLabel}
            </Button>
          )}
        </div>
      </div>
    </div>
  );
}

function OnboardingStepBody({
  guide,
  mobileFooter,
  children,
}: {
  readonly guide: boolean;
  readonly mobileFooter?: ReactNode;
  readonly children: ReactNode;
}) {
  const mobile = useMobileOnboarding();
  return (
    <div
      className={cn(
        "min-h-0 flex-1 overflow-y-auto p-6 max-sm:flex-[1_0_auto] max-sm:overflow-visible max-sm:px-5 max-sm:pt-5 lg:p-8",
        guide && "sm:[scrollbar-gutter:stable] lg:pt-[max(2rem,50cqh_-_16rem)]",
      )}
    >
      <div
        className={cn(
          "flex min-h-full flex-col",
          !guide && "sm:justify-center",
        )}
      >
        {children}
        {mobile && mobileFooter ? (
          <div className="mt-5">{mobileFooter}</div>
        ) : null}
      </div>
    </div>
  );
}

/**
 * Every sources-first step reads the same way: the app's rail on the left, and
 * the step centred on the canvas -- the question and its one action beside the
 * cards that answer it.
 */
interface OnboardingStepLayoutProps {
  /** Keep controls anchored while a guide changes content in place. */
  readonly guide?: boolean;
  readonly currentStep: number;
  readonly totalSteps: number;
  readonly showProgress?: boolean;
  readonly title: ReactNode;
  readonly description: ReactNode;
  readonly mobileTitle?: string;
  readonly mobileDescription?: string;
  /** Secondary information follows the task on small screens. */
  readonly mobileFooter?: ReactNode;
  readonly primaryAction?: ReactNode;
  readonly primaryLabel: ReactNode;
  /** Use neutral when the step's main action sits in its content. */
  readonly primaryVariant?: "default" | "neutral";
  readonly onPrimary: () => void;
  readonly primaryDisabled?: boolean;
  readonly primaryBusy?: boolean;
  readonly secondaryAction?: ReactNode;
  readonly secondaryLabel?: string;
  readonly onSecondary?: () => void;
  readonly onBack?: () => void;
  readonly trustPoints?: readonly string[];
  /** A line under the action, for a step that carries an offer or a note. */
  readonly footnote?: ReactNode;
  /** A block closing the explanation, below everything else it says. */
  readonly supplement?: ReactNode;
  /** An example of the step's outcome, between its introduction and trust copy. */
  readonly illustration?: ReactNode;
  readonly children: ReactNode;
}

export function OnboardingStepLayout({
  guide = false,
  currentStep,
  totalSteps,
  showProgress = true,
  title,
  description,
  mobileTitle,
  mobileDescription,
  mobileFooter,
  primaryAction,
  primaryLabel,
  primaryVariant,
  onPrimary,
  primaryDisabled = false,
  primaryBusy = false,
  secondaryAction,
  secondaryLabel,
  onSecondary,
  onBack,
  trustPoints,
  footnote,
  supplement,
  illustration,
  children,
}: OnboardingStepLayoutProps) {
  const { t } = useTranslation();
  const progress = showProgress ? (
    <OnboardingStepProgress current={currentStep} total={totalSteps} />
  ) : null;
  const canSkipPreview = useGet(canSkipPreviewOnboarding$);
  const pageSignal = useGet(pageSignal$);
  const [skipLoadable, skipPreview] = useLoadableSet(skipPreviewOnboarding$);
  const skipping = canSkipPreview && skipLoadable.state === "loading";
  const secondaryActionLabel = canSkipPreview
    ? t(($) => {
        return $.onboarding.common.skip;
      })
    : secondaryLabel;
  const secondaryHandler = canSkipPreview
    ? () => {
        detach(skipPreview(pageSignal), Reason.DomCallback);
      }
    : onSecondary;

  return (
    <div className="relative box-border flex h-full max-h-full min-h-full w-full overflow-hidden bg-sidebar pb-safe text-foreground max-sm:bg-background">
      <SettingsDialogMount />
      <PersonalSubscriptionDialogs />
      {/* The app's own rail: the workspace at the top, the account at the
          bottom, both as the marks the sidebar nav already uses. A phone
          gives the step the whole width instead. */}
      <div className="flex w-14 shrink-0 flex-col items-center justify-between py-3 max-sm:hidden">
        <OrgSwitcherCompact />
        <OnboardingAccount />
      </div>
      <main
        key={currentStep}
        className={cn(
          "flex min-h-0 min-w-0 flex-1 flex-col overflow-y-auto lg:grid lg:grid-cols-[minmax(0,calc(50%_-_1.75rem))_minmax(0,calc(50%_+_1.75rem))] lg:grid-rows-[minmax(0,1fr)] lg:overflow-hidden",
          // Center a 32rem desktop area regardless of the step's height.
          // Start the progress bar 2rem earlier to align the title with the controls.
          guide && "max-lg:[scrollbar-gutter:stable] lg:[container-type:size]",
        )}
      >
        <OnboardingStepTopBar
          progress={progress}
          secondaryAction={canSkipPreview ? undefined : secondaryAction}
          secondaryLabel={secondaryActionLabel}
          onSecondary={secondaryHandler}
          secondaryDisabled={canSkipPreview && (skipping || primaryBusy)}
          secondaryBusy={skipping}
          onBack={onBack}
        />
        {/* The rail is 3.5rem wide, so account for half of it in each track:
            the sheet begins at the viewport's actual midpoint. */}
        <div
          className={cn(
            "w-full min-w-0 px-6 pt-8 pb-6 max-sm:px-5 max-sm:pt-2 max-sm:pb-0 lg:overflow-y-auto lg:px-10 lg:pb-10",
            illustration ? "lg:pt-24" : "lg:pt-28",
            guide && "lg:pt-[max(2rem,50cqh_-_18rem)]",
          )}
        >
          <div className="lg:mx-auto lg:w-full lg:max-w-[480px]">
            <div className={cn("max-sm:hidden", guide && "lg:min-h-1.5")}>
              {progress}
            </div>
            <OnboardingStepExplanation
              guide={guide}
              title={title}
              description={description}
              mobileTitle={mobileTitle}
              mobileDescription={mobileDescription}
              trustPoints={trustPoints}
              footnote={footnote}
              supplement={supplement}
              illustration={illustration}
            />
          </div>
        </div>
        {/* The answers sit on the app's own sheet, taking the other half. A
            phone drops the sheet: the step runs full-bleed and scrolls as one
            page, so the answers are never squeezed under the question. */}
        <div className="m-2 mt-0 flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden rounded-xl border border-border bg-background max-sm:m-0 max-sm:flex-[1_0_auto] max-sm:overflow-visible max-sm:rounded-none max-sm:border-0 lg:ml-0 lg:mt-2">
          <OnboardingStepBody guide={guide} mobileFooter={mobileFooter}>
            {children}
          </OnboardingStepBody>
          <OnboardingStepActions
            guide={guide}
            primaryAction={primaryAction}
            primaryLabel={primaryLabel}
            primaryVariant={primaryVariant}
            onPrimary={onPrimary}
            primaryDisabled={primaryDisabled || skipping}
            primaryBusy={primaryBusy}
            secondaryAction={canSkipPreview ? undefined : secondaryAction}
            secondaryLabel={secondaryActionLabel}
            onSecondary={secondaryHandler}
            secondaryDisabled={canSkipPreview && (skipping || primaryBusy)}
            secondaryBusy={skipping}
            onBack={onBack}
          />
        </div>
      </main>
    </div>
  );
}
