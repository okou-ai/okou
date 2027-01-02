import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, cn, CopyButton } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { ChevronRight, LoaderCircle } from "lucide-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  developerBack$,
  developerGuide$,
  developerProgress$,
  goBackInDeveloperGuide$,
} from "../../signals/onboarding/developer-guide.ts";
import { finishDeveloperGuide$ } from "../../signals/onboarding/onboarding-actions.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { stepSurface } from "./onboarding-step-parts.tsx";

/** Every guide step keeps the same frame, so only its content changes. */
export function GuideLayout({
  title,
  hint,
  illustration,
  supplement,
  primary,
  children,
}: {
  readonly title: string;
  readonly hint: string;
  readonly illustration: ReactNode;
  readonly supplement?: ReactNode;
  readonly primary?: {
    readonly label: string;
    readonly disabled?: boolean;
    /** Leaves setup and opens Okou, with the computer or session beside it. */
    readonly finish?: "home" | "panel";
    readonly onClick?: () => void;
  };
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const { stage } = useGet(developerGuide$);
  const { current, total } = useGet(developerProgress$);
  const back = useGet(developerBack$);
  const goBack = useSet(goBackInDeveloperGuide$);
  const signal = useGet(pageSignal$);
  const [completion, finish] = useLoadableSet(finishDeveloperGuide$);
  const busy = completion.state === "loading";
  const leave = (open: boolean) => {
    detach(finish(open, signal), Reason.DomCallback);
  };
  return (
    <OnboardingStepLayout
      guide={stage === "mcp" ? "media" : true}
      currentStep={current}
      totalSteps={total}
      title={title}
      description={hint}
      illustration={illustration}
      supplement={supplement}
      onBack={back && !busy ? goBack : undefined}
      primaryLabel={primary?.label ?? ""}
      primaryAction={primary ? undefined : false}
      primaryDisabled={primary?.disabled || busy}
      primaryBusy={busy && Boolean(primary)}
      onPrimary={() => {
        primary?.onClick?.();
        if (primary?.finish) {
          leave(primary.finish === "panel");
        }
      }}
      secondaryLabel={
        stage === "goals"
          ? t(($) => {
              return $.onboarding.developer.skip;
            })
          : undefined
      }
      onSecondary={
        stage === "goals"
          ? () => {
              leave(false);
            }
          : undefined
      }
    >
      <div className="mx-auto grid w-full max-w-[640px] grid-cols-1 wrap-anywhere">
        {children}
        {completion.state === "hasError" && (
          <p role="alert" className="mt-4 text-sm text-destructive">
            {t(($) => {
              return $.shared.errorBoundary.title;
            })}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}

/**
 * One card per choice. The mark stands on its own, without a frame. A card that
 * leads on is one target; a card that needs an account carries its own button.
 */
export function GuideRow({
  icon,
  title,
  hint,
  status,
  action,
  onClick,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly hint: string;
  readonly status?: ReactNode;
  readonly action?: {
    readonly id: string;
    readonly label: string;
    readonly pending?: boolean;
  };
  readonly onClick?: () => void;
}) {
  const content = (
    <>
      <span
        aria-hidden
        className="grid size-8 shrink-0 place-items-center [&_svg]:shrink-0"
      >
        {icon}
      </span>
      <span className="grid min-w-0 flex-1 gap-1">
        <span
          id={action && `${action.id}-title`}
          className="text-base leading-5 font-medium"
        >
          {title}
        </span>
        <span className="text-sm leading-5 text-pretty text-muted-foreground">
          {hint}
        </span>
      </span>
      {status && (
        <span className="flex shrink-0 items-center gap-1.5 text-sm">
          {status}
        </span>
      )}
    </>
  );
  const row =
    "flex w-full min-w-0 items-center gap-3 p-4 text-left sm:gap-4 sm:px-6";
  if (action || !onClick) {
    return (
      <div className={stepSurface({ className: row })}>
        {content}
        {action && (
          <Button
            id={action.id}
            aria-labelledby={`${action.id} ${action.id}-title`}
            size="sm"
            variant="neutral"
            className="shrink-0"
            pending={action.pending}
            onClick={onClick}
          >
            {action.label}
          </Button>
        )}
      </div>
    );
  }
  return (
    <button
      type="button"
      onClick={onClick}
      className={stepSurface({
        interactive: true,
        className: cn(row, "focus-visible:ring-2 focus-visible:ring-ring"),
      })}
    >
      {content}
      <ChevronRight
        size={18}
        aria-hidden
        className="shrink-0 text-muted-foreground"
      />
    </button>
  );
}

/** One choice per row, led by a picture of what it opens. */
export function GuideChoice({
  icon,
  preview,
  title,
  hint,
  onClick,
}: {
  /** Takes the place of the picture on phones. */
  readonly icon: ReactNode;
  readonly preview: ReactNode;
  readonly title: string;
  readonly hint: string;
  readonly onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={stepSurface({
        interactive: true,
        className:
          "flex w-full min-w-0 items-center gap-3 p-4 text-left focus-visible:ring-2 focus-visible:ring-ring sm:gap-6 sm:p-2 sm:pr-6",
      })}
    >
      <span
        aria-hidden
        className="grid size-8 shrink-0 place-items-center sm:hidden"
      >
        {icon}
      </span>
      <span className="hidden w-60 shrink-0 sm:block lg:max-xl:w-48">
        {preview}
      </span>
      <span className="grid min-w-0 flex-1 gap-1">
        <span className="text-base leading-5 font-medium text-pretty">
          {title}
        </span>
        <span className="text-sm leading-5 text-pretty text-muted-foreground">
          {hint}
        </span>
      </span>
      <ChevronRight
        size={18}
        aria-hidden
        className="shrink-0 text-muted-foreground"
      />
    </button>
  );
}

/** One of two things to do on a page, in order. */
export function GuideSection({
  step,
  title,
  children,
}: {
  readonly step: 1 | 2;
  readonly title: string;
  readonly children: ReactNode;
}) {
  const id = `guide-section-${step}`;
  return (
    <section
      aria-labelledby={id}
      className={cn("grid grid-cols-1 gap-3", step > 1 && "mt-8")}
    >
      <h2
        id={id}
        className="flex items-center gap-2 text-base leading-6 font-medium"
      >
        <span className="grid size-6 shrink-0 place-items-center rounded-full bg-muted text-xs">
          {step}
        </span>
        {title}
      </h2>
      {children}
    </section>
  );
}

/** The computers or apps a prompt can be for. */
export function GuidePicker({ children }: { readonly children: ReactNode }) {
  return (
    <div className="grid auto-rows-fr grid-cols-3 gap-2 sm:gap-3">
      {children}
    </div>
  );
}

export function GuidePick({
  icon,
  title,
  status,
  selected,
  disabled,
  pending,
  add,
  onClick,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly status?: ReactNode;
  readonly selected?: boolean;
  readonly disabled?: boolean;
  readonly pending?: boolean;
  /** Adds a choice instead of being one. */
  readonly add?: boolean;
  readonly onClick: () => void;
}) {
  return (
    <button
      type="button"
      aria-pressed={add ? undefined : Boolean(selected)}
      aria-busy={pending}
      disabled={disabled}
      onClick={pending || selected ? undefined : onClick}
      className={stepSurface({
        interactive: !disabled,
        selected,
        className: cn(
          "flex min-h-26 min-w-0 flex-col items-center justify-center gap-2 px-1 py-2 text-center focus-visible:ring-2 focus-visible:ring-ring",
          // Beside its icon a long word breaks, so narrow cards stay stacked.
          "sm:max-lg:min-h-18 sm:max-lg:flex-row sm:max-lg:justify-start sm:max-lg:gap-3 sm:max-lg:p-3 sm:max-lg:text-left",
          "xl:min-h-18 xl:flex-row xl:justify-start xl:gap-3 xl:p-3 xl:text-left",
          add && "border-dashed shadow-none",
          disabled && "opacity-60",
        ),
      })}
    >
      <span
        aria-hidden
        className="grid size-8 shrink-0 place-items-center [&_svg]:shrink-0"
      >
        {icon}
      </span>
      <span className="grid min-w-0 gap-0.5">
        <span className="text-sm leading-5 font-medium text-pretty wrap-anywhere">
          {title}
        </span>{" "}
        {status && (
          <span className="flex justify-center text-xs leading-4 text-muted-foreground sm:max-lg:justify-start xl:justify-start">
            {status}
          </span>
        )}
      </span>
    </button>
  );
}

/** Holds the prompt's place, so choosing does not move the page. */
export function GuideAwaiting({ children }: { readonly children: ReactNode }) {
  return (
    <p className="grid min-h-84 place-items-center rounded-surface bg-muted/60 p-6 text-center text-sm text-muted-foreground">
      {children}
    </p>
  );
}

export function GuideCopy({
  text,
  label,
  onCopied,
}: {
  readonly text: string;
  /** Accessible name of the copy button. */
  readonly label: string;
  readonly onCopied?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <CopyButton
      key={text}
      copyAction={async () => {
        await navigator.clipboard.writeText(text);
        onCopied?.();
        return true;
      }}
      showTooltip={false}
      onCopyFailed={() => {
        toast.error(
          t(($) => {
            return $.onboarding.developer.copyError;
          }),
        );
      }}
      render={(props, { copied }) => {
        return (
          <Button
            {...props}
            size="sm"
            variant="neutral"
            // The icon-only defaults would shrink the padding.
            className="group min-w-24 shrink-0"
            aria-label={label}
          >
            {props.children}
            {t(($) => {
              return copied ? $.chat.actions.copied : $.chat.actions.copy;
            })}
          </Button>
        );
      }}
    />
  );
}

/** A command on a quiet fill, with its copy button beside it. */
export function GuideCommand({
  text,
  label,
  onCopied,
}: {
  readonly text: string;
  readonly label: string;
  readonly onCopied?: () => void;
}) {
  return (
    <div className="flex min-w-0 items-center justify-between gap-3">
      <code
        dir="ltr"
        className="min-w-0 flex-1 font-mono text-[13px] leading-5 wrap-anywhere select-all"
      >
        {text}
      </code>
      <GuideCopy text={text} label={label} onCopied={onCopied} />
    </div>
  );
}

export function GuideCard({
  className,
  children,
}: {
  readonly className?: string;
  readonly children: ReactNode;
}) {
  return (
    <section
      className={stepSurface({
        className: cn("grid min-w-0 grid-cols-1 gap-5 p-4 sm:p-6", className),
      })}
    >
      {children}
    </section>
  );
}

export const guideInset =
  "min-w-0 rounded-surface-compact bg-muted p-4 text-sm";

export function GuideLoading() {
  const { t } = useTranslation();
  return (
    <div role="status" className="grid min-h-40 place-items-center">
      <LoaderCircle
        size={20}
        aria-label={t(($) => {
          return $.webTerminal.connecting;
        })}
        className="text-muted-foreground motion-safe:animate-spin"
      />
    </div>
  );
}
