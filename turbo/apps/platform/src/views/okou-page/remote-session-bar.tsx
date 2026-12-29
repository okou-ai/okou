import {
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  ToggleButton,
  TooltipHint,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { Menu, MousePointer2, Users, ShieldCheck } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

export function RemoteSessionBar({
  controlling,
  covered,
  menu,
  onToggle,
  resolution,
  statistics,
  children,
}: {
  readonly controlling: boolean;
  readonly covered?: boolean;
  readonly menu: ReactNode;
  readonly onToggle: () => void;
  readonly resolution: ReactNode;
  readonly statistics?: ReactNode;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const inControl = t(($) => {
    return $.remoteDesktop.controlling;
  });
  const viewOnly = t(($) => {
    return $.remoteDesktop.watching;
  });
  const status = controlling ? inControl : viewOnly;
  const action = controlling
    ? t(($) => {
        return $.remoteDesktop.release;
      })
    : t(($) => {
        return $.remoteDesktop.control;
      });
  // Reserve the longer translation so switching modes keeps the controls in place.
  const mode = (
    <span
      data-alternate={controlling ? viewOnly : inControl}
      className="grid whitespace-nowrap after:invisible after:col-start-1 after:row-start-1 after:content-[attr(data-alternate)]"
    >
      <span className="col-start-1 row-start-1">{status}</span>
    </span>
  );
  const label = t(($) => {
    return $.remoteDesktop.options;
  });
  return (
    <header className="relative z-10 flex min-h-11 shrink-0 items-center gap-2 bg-background px-2 py-1.5 @md:px-4">
      <div className="flex min-w-0 items-center gap-2 text-xs text-muted-foreground @md:text-sm">
        {covered && (
          <ShieldCheck
            size={16}
            role="img"
            className="shrink-0 text-primary"
            aria-label={t(($) => {
              return $.remoteDesktop.privacyOn;
            })}
          />
        )}
        <Users
          size={16}
          aria-hidden
          className="hidden shrink-0 @[24rem]:block"
        />
        <span>
          {t(($) => {
            return $.remoteDesktop.visibility;
          })}
        </span>
      </div>
      <span className="sr-only" role="status">
        {status}
      </span>
      <div className="ml-auto hidden min-h-8 shrink-0 items-center gap-3 @[60rem]:flex">
        {statistics}
        <div className="flex items-center gap-2">
          {resolution}
          <TooltipHint
            role="tooltip"
            side="bottom"
            render={
              <ToggleButton
                aria-label={t(($) => {
                  return $.remoteDesktop.input;
                })}
                aria-description={action}
                selected={controlling}
                onClick={onToggle}
                className={cn(
                  "h-8 shrink-0 justify-center gap-1.5 px-2.5 py-0",
                  controlling ? "hover:bg-primary/20" : "text-foreground",
                )}
              >
                <MousePointer2 size={16} aria-hidden />
                {mode}
              </ToggleButton>
            }
          >
            {action}
          </TooltipHint>
          {children}
        </div>
      </div>
      <div className="ml-auto shrink-0 @[60rem]:hidden">
        <DropdownMenu>
          <DropdownMenuTrigger
            aria-label={label}
            aria-description={status}
            className={buttonVariants({
              variant: "outline",
              size: "sm",
              className: controlling
                ? "border-primary/40 bg-primary/10 text-selected-foreground hover:bg-primary/20 data-popup-open:bg-primary/20"
                : "data-popup-open:bg-state-hover",
            })}
          >
            {mode}
            <Menu size={16} aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" localPortal className="min-w-44">
            {menu}
          </DropdownMenuContent>
        </DropdownMenu>
      </div>
    </header>
  );
}
