import type { ReactNode } from "react";
import { useSet } from "ccstate-react";
import { chooseDeveloperTarget$ } from "../../signals/onboarding/developer-guide.ts";
import { useTranslation } from "react-i18next";
import { Button, cn, CopyButton, surfaceVariants } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { ArrowLeftRight, ChevronDown, ChevronRight } from "lucide-react";

export function GuideRow({
  icon,
  title,
  hint,
  onClick,
  inline = false,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly hint: ReactNode;
  readonly onClick?: () => void;
  readonly inline?: boolean;
}) {
  return (
    <button
      type="button"
      disabled={!onClick}
      onClick={onClick}
      className={cn(
        "flex min-w-0 items-center gap-3 text-left focus-visible:ring-2 focus-visible:ring-ring sm:gap-4",
        inline
          ? "rounded-lg px-2 py-3 enabled:hover:bg-state-hover"
          : surfaceVariants({
              interactive: Boolean(onClick),
              className: "w-full p-4 sm:p-6",
            }),
      )}
    >
      <span
        aria-hidden
        className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-nested-fill sm:size-12"
      >
        {icon}
      </span>
      <span className="grid min-w-0 flex-1 gap-1">
        <span className="wrap-anywhere text-base font-medium">{title}</span>
        <span className="text-sm leading-5 text-pretty text-muted-foreground">
          {hint}
        </span>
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
  title,
  text,
  label,
  primary = false,
  code = false,
  hint,
}: {
  readonly title: string;
  readonly text: string;
  /** Accessible name of the copy button. */
  readonly label: string;
  readonly primary?: boolean;
  readonly code?: boolean;
  readonly hint?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-4 sm:gap-5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-lg leading-6 font-medium">{title}</h2>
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
              <Button
                {...props}
                variant={primary ? "default" : "neutral"}
                // The icon-only defaults would shrink the padding and replace the fill on hover.
                className={cn("group", primary && "[&_svg]:text-current")}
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
      </div>
      {hint && (
        <p className="text-sm leading-6 text-pretty text-muted-foreground">
          {hint}
        </p>
      )}
      {code ? (
        <code
          dir="ltr"
          className="block rounded-xl bg-muted p-4 font-mono text-sm leading-6 wrap-anywhere select-all"
        >
          {text}
        </code>
      ) : (
        <p className="min-h-28 text-base leading-7 wrap-anywhere select-text sm:min-h-14">
          {text}
        </p>
      )}
    </div>
  );
}

export function GuideDisclosure({
  title,
  last = false,
  children,
}: {
  readonly title: string;
  readonly last?: boolean;
  readonly children: ReactNode;
}) {
  return (
    <details className="border-t border-divider">
      <summary
        className={cn(
          "flex cursor-default list-none items-center justify-between gap-3 pt-4 text-sm font-medium text-muted-foreground hover:text-foreground [&::-webkit-details-marker]:hidden",
          last ? "pb-0 [[open]>&]:pb-3" : "pb-4",
        )}
      >
        {title}
        <ChevronDown
          size={16}
          aria-hidden
          className="shrink-0 [[open]>summary>&]:rotate-180"
        />
      </summary>
      <div
        className={cn(
          "text-sm leading-6 text-muted-foreground",
          last ? "pb-0" : "pb-4",
        )}
      >
        {children}
      </div>
    </details>
  );
}

export function SwitchDevice({ disabled }: { readonly disabled?: boolean }) {
  const { t } = useTranslation();
  const choose = useSet(chooseDeveloperTarget$);
  return (
    <Button
      variant="neutral"
      size="sm"
      disabled={disabled}
      onClick={() => {
        choose(null);
      }}
    >
      <ArrowLeftRight aria-hidden className="hidden min-[360px]:block" />
      {t(($) => {
        return $.onboarding.developer.changeComputer;
      })}
    </Button>
  );
}
