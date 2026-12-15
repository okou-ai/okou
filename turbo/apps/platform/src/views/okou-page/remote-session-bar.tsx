import {
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { Menu, Users } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

export function RemoteSessionBar({
  session,
  controlling,
  menu,
  statistics,
  children,
}: {
  readonly session: "terminal" | "desktop";
  readonly controlling: boolean;
  readonly menu: ReactNode;
  readonly statistics?: ReactNode;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const terminal = session === "terminal";
  const status = (
    <span
      className={cn(
        "flex items-center gap-1.5 text-xs",
        controlling ? "font-medium text-primary" : "text-muted-foreground",
      )}
    >
      {controlling && (
        <span aria-hidden className="size-1.5 rounded-full bg-primary" />
      )}
      {controlling
        ? t(($) => {
            return $.remoteDesktop.controlling;
          })
        : terminal
          ? t(($) => {
              return $.webTerminal.watching;
            })
          : t(($) => {
              return $.remoteDesktop.watching;
            })}
    </span>
  );
  const label = terminal
    ? t(($) => {
        return $.webTerminal.options;
      })
    : t(($) => {
        return $.remoteDesktop.options;
      });
  return (
    <header className="flex min-h-11 shrink-0 items-center gap-2 bg-background px-2 py-1.5 @md:px-4">
      <div className="flex min-w-0 items-center gap-2 text-xs text-muted-foreground @md:text-sm">
        <Users
          size={16}
          aria-hidden
          className="hidden shrink-0 @[24rem]:block"
        />
        <span>
          {terminal
            ? t(($) => {
                return $.webTerminal.visibility;
              })
            : t(($) => {
                return $.remoteDesktop.visibility;
              })}
        </span>
      </div>
      <div
        className={cn(
          "ml-auto hidden min-h-8 shrink-0 items-center gap-3",
          terminal ? "@[40rem]:flex" : "@[60rem]:flex",
        )}
      >
        {statistics}
        <div role="status">{status}</div>
        {children}
      </div>
      <div
        className={cn(
          "relative z-10 ml-auto shrink-0",
          terminal ? "@[40rem]:hidden" : "@[60rem]:hidden",
        )}
      >
        <DropdownMenu>
          <DropdownMenuTrigger
            aria-label={label}
            title={label}
            className={cn(
              buttonVariants({ variant: "quiet", size: "icon-sm" }),
              "relative",
            )}
          >
            <Menu size={16} aria-hidden />
            {controlling && (
              <span
                aria-hidden
                className="absolute top-1 right-1 size-1.5 rounded-full bg-primary"
              />
            )}
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" localPortal className="min-w-48">
            <div className="px-2 py-1.5">{status}</div>
            <DropdownMenuSeparator />
            {menu}
          </DropdownMenuContent>
        </DropdownMenu>
      </div>
    </header>
  );
}
