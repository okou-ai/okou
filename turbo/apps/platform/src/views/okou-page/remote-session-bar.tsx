import {
  cn,
  Button,
  Popover,
  PopoverTrigger,
  PopoverContent,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  ToggleButton,
  TooltipHint,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { Eye, Menu, MousePointer2, Users, ShieldCheck } from "lucide-react";
import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import type { DesktopSignals } from "../../signals/remote-desktop.ts";
import { useTranslation } from "react-i18next";

function useInputMode(
  controlling: boolean,
  onToggle: () => void,
  compact = false,
) {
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
      className="grid min-w-0 overflow-hidden whitespace-nowrap after:invisible after:col-start-1 after:row-start-1 after:content-[attr(data-alternate)]"
    >
      <span className="col-start-1 row-start-1 truncate">{status}</span>
    </span>
  );
  const toggle = (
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
            compact && "max-w-36 px-1.5 text-xs @lg:px-2 @lg:text-[13px]",
            controlling ? "hover:bg-primary/20" : "text-foreground",
            compact &&
              (controlling
                ? "text-[#ffc55b]"
                : "border-on-filled/15 bg-on-filled/10 text-on-filled hover:text-on-filled"),
          )}
        >
          {compact && !controlling ? (
            <Eye size={16} className="hidden @lg:block" aria-hidden />
          ) : (
            <MousePointer2
              size={16}
              className={compact ? "hidden @lg:block" : undefined}
              aria-hidden
            />
          )}
          {mode}
        </ToggleButton>
      }
    >
      {action}
    </TooltipHint>
  );
  return { status, mode, toggle };
}

export function SidebarDesktopControls({
  signals,
  controlling,
}: {
  readonly signals: DesktopSignals;
  readonly controlling: boolean;
}) {
  const { t } = useTranslation();
  const catalog = useGet(signals.displays$);
  const covered = catalog?.privacy && catalog.privacy.current !== "off";
  const { status, toggle } = useInputMode(
    controlling,
    useSet(signals.toggle$),
    true,
  );
  const info = t(($) => {
    return covered ? $.remoteDesktop.privacyOn : $.remoteDesktop.visibility;
  });
  return (
    <>
      <Popover>
        <PopoverTrigger
          render={
            <Button
              variant="quiet"
              size="icon-sm"
              aria-label={info}
              className={cn(
                "hover:bg-on-filled/10",
                covered
                  ? "text-primary hover:text-primary"
                  : "text-on-filled/70 hover:text-on-filled",
              )}
            />
          }
        >
          {covered ? <ShieldCheck /> : <Users />}
        </PopoverTrigger>
        <PopoverContent className="max-w-[90vw] text-sm">
          {info}
          {covered && (
            <p className="mt-1 text-muted-foreground">
              {t(($) => {
                return $.remoteDesktop.privacyHint;
              })}
            </p>
          )}
        </PopoverContent>
      </Popover>
      <span className="sr-only" role="status">
        {status}
      </span>
      {toggle}
    </>
  );
}

export function RemoteSessionBar({
  controlling,
  covered,
  menu,
  onToggle,
  resolution,
  statistics,
}: {
  readonly controlling: boolean;
  readonly covered?: boolean;
  readonly menu: ReactNode;
  readonly onToggle: () => void;
  readonly resolution: ReactNode;
  readonly statistics?: ReactNode;
}) {
  const { t } = useTranslation();
  const { status, mode, toggle } = useInputMode(controlling, onToggle);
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
          {toggle}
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
