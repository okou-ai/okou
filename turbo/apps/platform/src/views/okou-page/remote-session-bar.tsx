import { cn } from "@okouai/ui";
import { Users } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

export function RemoteSessionBar({
  session,
  controlling,
  statistics,
  children,
}: {
  readonly session: "terminal" | "desktop";
  readonly controlling: boolean;
  readonly statistics?: ReactNode;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const terminal = session === "terminal";
  return (
    <header className="flex min-h-11 shrink-0 flex-wrap items-center gap-x-3 gap-y-1 bg-background px-4 py-1.5">
      <div className="flex min-w-0 items-center gap-2 text-sm text-muted-foreground">
        <Users size={16} aria-hidden className="shrink-0" />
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
      <div className="ml-auto flex min-h-8 min-w-0 flex-wrap items-center justify-end gap-x-3 gap-y-1">
        {statistics}
        <span
          role="status"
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
        {children}
      </div>
    </header>
  );
}
