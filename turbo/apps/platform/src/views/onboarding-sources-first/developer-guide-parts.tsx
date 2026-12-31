import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, cn, CopyButton, surfaceVariants } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { ChevronRight } from "lucide-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  developerBack$,
  developerGuide$,
  goBackInDeveloperGuide$,
} from "../../signals/onboarding/developer-guide.ts";
import { finishDeveloperGuide$ } from "../../signals/onboarding/onboarding-actions.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";

const progress = {
  remote: ["mcp", "device", "prompt"],
  phone: ["mcp", "device", "sessions", "prompt"],
  apps: ["mcp", "apps", "prompt"],
} as const;

/** Every guide step keeps the same frame, so only its content changes. */
export function GuideLayout({
  title,
  hint,
  illustration,
  supplement,
  primary,
  prompt = false,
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
  readonly prompt?: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const { stage, goal } = useGet(developerGuide$);
  const back = useGet(developerBack$);
  const goBack = useSet(goBackInDeveloperGuide$);
  const signal = useGet(pageSignal$);
  const [completion, finish] = useLoadableSet(finishDeveloperGuide$);
  const busy = completion.state === "loading";
  const steps: readonly string[] = goal ? progress[goal] : [];
  const step = steps.indexOf(prompt ? "prompt" : stage) + 1;
  const leave = (open: boolean) => {
    detach(finish(open, signal), Reason.DomCallback);
  };
  return (
    <OnboardingStepLayout
      guide
      currentStep={Math.max(step, 1)}
      totalSteps={Math.max(steps.length, 1)}
      showProgress={step > 0}
      title={title}
      description={hint}
      illustration={illustration}
      supplement={supplement}
      onBack={back && !busy ? goBack : undefined}
      primaryLabel={primary?.label}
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

/** One card per choice. The mark stands on its own, without a frame. */
export function GuideRow({
  icon,
  title,
  hint,
  status,
  label,
  disabled = false,
  onClick,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly hint: string;
  readonly status?: ReactNode;
  readonly label?: string;
  readonly disabled?: boolean;
  readonly onClick: () => void;
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      aria-label={label}
      onClick={onClick}
      className={surfaceVariants({
        interactive: !disabled,
        className:
          "flex w-full min-w-0 items-center gap-3 p-4 text-left focus-visible:ring-2 focus-visible:ring-ring sm:gap-4 sm:px-6",
      })}
    >
      <span
        aria-hidden
        className="grid size-8 shrink-0 place-items-center [&_svg]:shrink-0"
      >
        {icon}
      </span>
      <span className="grid min-w-0 flex-1 gap-1">
        <span className="text-base leading-5 font-medium">{title}</span>
        <span className="text-sm leading-5 text-pretty text-muted-foreground">
          {hint}
        </span>
      </span>
      {status && (
        <span className="flex shrink-0 items-center gap-1.5 text-sm">
          {status}
        </span>
      )}
      {!disabled && (
        <ChevronRight
          size={18}
          aria-hidden
          className="shrink-0 text-muted-foreground"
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
            return $.onboarding.sourcesFirst.skills.copyError;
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
      className={surfaceVariants({
        className: cn("grid min-w-0 grid-cols-1 gap-5 p-4 sm:p-6", className),
      })}
    >
      {children}
    </section>
  );
}

export const guideInset =
  "min-w-0 rounded-surface-compact bg-nested-fill p-4 text-sm";
