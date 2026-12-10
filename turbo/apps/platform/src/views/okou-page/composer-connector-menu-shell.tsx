import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Monitor, Plus, Search, X } from "lucide-react";
import { Button, cn, Input, PopoverClose } from "@okouai/ui";

function ConnectorSearch({
  search,
  onSearchChange,
  bounded,
}: {
  readonly search: string;
  readonly onSearchChange: (search: string) => void;
  readonly bounded: boolean;
}) {
  const { t } = useTranslation();
  if (bounded) {
    const label = t(($) => {
      return $.chat.connectors.find;
    });
    return (
      <div className="flex shrink-0 items-center gap-1.5 border-b border-divider px-2.5 py-2">
        <div className="relative min-w-0 flex-1">
          <Search
            size={16}
            aria-hidden
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
          />
          <Input
            type="search"
            aria-label={label}
            placeholder={label}
            value={search}
            className="pl-8"
            onChange={(event) => {
              return onSearchChange(event.currentTarget.value);
            }}
          />
        </div>
        <PopoverClose
          render={
            <Button
              size="icon-sm"
              variant="quiet"
              className="sm:hidden"
              aria-label={t(($) => {
                return $.workflows.common.close;
              })}
            />
          }
        >
          <X size={16} aria-hidden />
        </PopoverClose>
      </div>
    );
  }
  return (
    <div className="mt-1 flex shrink-0 items-center gap-2 px-3 py-1 border-b border-border/50">
      <Search
        size={16}
        aria-hidden="true"
        className="pointer-events-none shrink-0 text-muted-foreground"
      />
      <input
        type="text"
        aria-label={t(($) => {
          return $.chat.connectors.find;
        })}
        placeholder={t(($) => {
          return $.chat.connectors.find;
        })}
        value={search}
        onChange={(event) => {
          onSearchChange(event.currentTarget.value);
        }}
        className="min-w-0 w-full bg-transparent text-sm text-foreground placeholder:text-muted-foreground outline-none"
      />
    </div>
  );
}

function ConnectionSetupActions({
  onOpenAddDialog,
  onOpenComputerUse,
}: {
  readonly onOpenAddDialog: () => void;
  readonly onOpenComputerUse: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex shrink-0 flex-col p-1">
      <PopoverClose
        render={
          <button
            type="button"
            className="flex w-full items-center gap-2 px-2 py-1.5 rounded-md text-sm text-foreground hover:bg-state-hover transition-colors"
            onClick={onOpenAddDialog}
          >
            <span className="flex h-5 w-5 shrink-0 items-center justify-center rounded-md border border-border/60 text-muted-foreground">
              <Plus size={13} />
            </span>
            {t(($) => {
              return $.chat.connectors.addConnectors;
            })}
          </button>
        }
      />
      <PopoverClose
        render={
          <button
            type="button"
            className="flex w-full items-center gap-2 px-2 py-1.5 rounded-md text-sm text-foreground hover:bg-state-hover transition-colors"
            onClick={onOpenComputerUse}
          >
            <span className="flex h-5 w-5 shrink-0 items-center justify-center text-muted-foreground">
              <Monitor size={16} aria-hidden />
            </span>
            {t(($) => {
              return $.chat.computerUse.connectMyComputer;
            })}
          </button>
        }
      />
    </div>
  );
}

/** The existing popup chrome is shared; only its connector/account content varies. */
export function ComposerConnectorMenuShell({
  children,
  footer,
  loading,
  hasContent,
  error,
  showSearch,
  search,
  onSearchChange,
  onOpenAddDialog,
  onOpenComputerUse,
  contentRole = "list",
  contentLabel,
  contentKey,
  bounded,
}: {
  readonly children: ReactNode;
  readonly footer: ReactNode;
  readonly loading: boolean;
  readonly hasContent: boolean;
  readonly error?: string;
  readonly showSearch: boolean;
  readonly search: string;
  readonly onSearchChange: (search: string) => void;
  readonly onOpenAddDialog: () => void;
  readonly onOpenComputerUse: () => void;
  readonly contentRole?: "list" | "group";
  readonly contentLabel?: string;
  readonly contentKey?: string;
  readonly bounded: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        "flex min-h-0 flex-col outline-none",
        bounded && "flex-1 overflow-y-auto",
        showSearch && !bounded && "h-100",
      )}
    >
      {error && (
        <div
          role="alert"
          className="flex items-center justify-between gap-2 p-3 text-sm text-destructive"
        >
          <span>{error}</span>
        </div>
      )}
      {(bounded || hasContent || loading) && (
        <div
          className={cn("flex min-h-0 flex-1 flex-col", bounded && "min-h-14")}
        >
          {showSearch && (
            <ConnectorSearch
              search={search}
              onSearchChange={onSearchChange}
              bounded={bounded}
            />
          )}
          {loading ? (
            <div className="flex min-h-0 flex-1 flex-col overflow-y-auto pt-1 pb-2 animate-pulse">
              {Array.from({ length: 3 }, (_, i) => {
                return (
                  <div key={i} className="flex items-center gap-2 px-3 py-2">
                    <span className="h-4 w-4 shrink-0 rounded bg-muted/50" />
                    <span className="h-3.5 w-20 rounded bg-muted/50 flex-1" />
                    <span className="h-3 w-6 rounded-full bg-muted/50" />
                  </div>
                );
              })}
            </div>
          ) : (
            <div
              key={contentKey}
              role={contentRole}
              aria-label={
                contentLabel ??
                t(($) => {
                  return $.chat.connectors.title;
                })
              }
              className={cn(
                "flex min-h-0 flex-1 flex-col overflow-y-auto pb-2",
                !showSearch && "max-h-67 pt-1",
              )}
            >
              {children}
            </div>
          )}
          <div className="mx-3 shrink-0 border-t border-border/50" />
        </div>
      )}
      <ConnectionSetupActions
        onOpenAddDialog={onOpenAddDialog}
        onOpenComputerUse={onOpenComputerUse}
      />
      {footer}
    </div>
  );
}
