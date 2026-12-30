import type { ReactNode } from "react";
import { useSet } from "ccstate-react";
import { finishDeveloperGuide$ } from "../../signals/onboarding/developer-guide.ts";
import { useTranslation } from "react-i18next";
import { Button, CopyButton, surfaceVariants } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { ChevronRight } from "lucide-react";

export function GuideRow({
  icon,
  title,
  hint,
  onClick,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly hint: ReactNode;
  readonly onClick?: () => void;
}) {
  return (
    <button
      type="button"
      disabled={!onClick}
      onClick={onClick}
      className={surfaceVariants({
        interactive: Boolean(onClick),
        className:
          "flex w-full items-center gap-3 p-4 text-left focus-visible:ring-2 focus-visible:ring-ring sm:gap-4 sm:p-5",
      })}
    >
      <span
        aria-hidden
        className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-nested-fill"
      >
        {icon}
      </span>
      <span className="grid min-w-0 flex-1 gap-1">
        <span className="wrap-anywhere text-base font-medium">{title}</span>
        <span className="text-sm leading-5 text-muted-foreground">{hint}</span>
      </span>
      {onClick && (
        <ChevronRight
          size={18}
          aria-hidden
          className="shrink-0 text-muted-foreground"
        />
      )}
    </button>
  );
}

export function CopyExample({
  text,
  label,
  code = false,
}: {
  readonly text: string;
  readonly label: string;
  readonly code?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={surfaceVariants({
        className: "grid min-w-0 gap-3 p-4 sm:p-5",
      })}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-sm font-medium">{label}</h2>
        <CopyButton
          key={text}
          text={text}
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
              <Button {...props} variant="neutral" size="sm" aria-label={label}>
                {props.children}
                {t(($) => {
                  return copied ? $.chat.actions.copied : $.chat.actions.copy;
                })}
              </Button>
            );
          }}
        />
      </div>
      {code ? (
        <code
          dir="ltr"
          className="block rounded-lg bg-muted px-3 py-2.5 font-mono text-xs wrap-anywhere select-all"
        >
          {text}
        </code>
      ) : (
        <p className="text-sm leading-6 wrap-anywhere select-text">{text}</p>
      )}
    </div>
  );
}

export function SetUpLater() {
  const { t } = useTranslation();
  const finish = useSet(finishDeveloperGuide$);
  return (
    <Button
      type="button"
      variant="quiet"
      size="lg"
      className="max-sm:w-full"
      onClick={finish}
    >
      {t(($) => {
        return $.onboarding.developer.later;
      })}
    </Button>
  );
}
