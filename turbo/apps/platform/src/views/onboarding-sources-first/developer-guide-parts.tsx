import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, cn, CopyButton } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { ChevronRight } from "lucide-react";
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

/** Two choices side by side, each led by a picture, like the role cards. */
export function GuideTiles({ children }: { readonly children: ReactNode }) {
  return (
    <div className="grid gap-3 sm:grid-cols-2 sm:grid-rows-[1fr_auto] sm:gap-x-4 sm:gap-y-0">
      {children}
    </div>
  );
}

export function GuideTile({
  icon,
  preview,
  title,
  hint,
  onClick,
}: {
  /** Takes the place of the picture on phones. */
  readonly icon?: ReactNode;
  readonly preview: ReactNode;
  readonly title: string;
  readonly hint?: string;
  readonly onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      className={stepSurface({
        interactive: true,
        className: cn(
          "min-w-0 text-center focus-visible:ring-2 focus-visible:ring-ring sm:row-span-2 sm:grid sm:grid-cols-1 sm:grid-rows-subgrid",
          icon &&
            "max-sm:flex max-sm:items-center max-sm:gap-3 max-sm:p-4 max-sm:text-left",
        ),
      })}
    >
      {icon && (
        <span
          aria-hidden
          className="grid size-8 shrink-0 place-items-center sm:hidden"
        >
          {icon}
        </span>
      )}
      <span className={cn("block p-2 pb-5", icon && "max-sm:hidden")}>
        {preview}
      </span>
      <span
        className={cn(
          "block px-4 pb-5 sm:pb-9 xl:px-8",
          icon && "max-sm:min-w-0 max-sm:flex-1 max-sm:p-0",
        )}
      >
        <span className="block text-sm font-medium max-sm:text-base max-sm:leading-5">
          {title}
        </span>
        {hint && (
          <span className="mt-1 block text-sm leading-5 text-pretty text-muted-foreground">
            {hint}
          </span>
        )}
      </span>
      {icon && (
        <ChevronRight
          size={18}
          aria-hidden
          className="shrink-0 text-muted-foreground sm:hidden"
        />
      )}
    </button>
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
