import { computersEnabled$ } from "../../signals/computers.ts";
import { useLastResolved } from "ccstate-react";
import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Monitor, Plus, Search, X } from "lucide-react";
import { Button, Input, PopoverClose, PopoverItem } from "@okouai/ui";

function ConnectorSearch({
  search,
  onSearchChange,
}: {
  readonly search: string;
  readonly onSearchChange: (search: string) => void;
}) {
  const { t } = useTranslation();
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

function ConnectionSetupActions({
  onOpenAddDialog,
  onOpenComputerUse,
}: {
  readonly onOpenAddDialog: () => void;
  readonly onOpenComputerUse: () => void;
}) {
  const computers = useLastResolved(computersEnabled$);
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  const { t } = useTranslation();
  return (
    <div className="flex shrink-0 flex-col p-1">
      <PopoverClose
        render={
          <PopoverItem onClick={onOpenAddDialog}>
            <span className="flex h-5 w-5 shrink-0 items-center justify-center rounded-md border border-border/60 text-muted-foreground">
              <Plus size={13} />
            </span>
            {t(($) => {
              return $.chat.connectors.addConnectors;
            })}
          </PopoverItem>
        }
      />
      {!computers && (
        <PopoverClose
          render={
            <PopoverItem onClick={onOpenComputerUse}>
              <span className="flex h-5 w-5 shrink-0 items-center justify-center text-muted-foreground">
                <Monitor size={16} aria-hidden />
              </span>
              {t(($) => {
                return sidebar
                  ? $.remoteDevices.addNode
                  : $.chat.computerUse.connectMyComputer;
              })}
            </PopoverItem>
          }
        />
      )}
    </div>
  );
}

/** The existing popup chrome is shared; only its connector/account content varies. */
export function ComposerConnectorMenuShell({
  children,
  footer,
  loading,
  error,
  search,
  onSearchChange,
  onOpenAddDialog,
  onOpenComputerUse,
  contentKey,
}: {
  readonly children: ReactNode;
  readonly footer: ReactNode;
  readonly loading: boolean;
  readonly error?: string;
  readonly search: string;
  readonly onSearchChange: (search: string) => void;
  readonly onOpenAddDialog: () => void;
  readonly onOpenComputerUse: () => void;
  readonly contentKey?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-h-0 flex-1 flex-col overflow-y-auto outline-none">
      {error && (
        <div
          role="alert"
          className="flex items-center justify-between gap-2 p-3 text-sm text-destructive"
        >
          <span>{error}</span>
        </div>
      )}
      <div className="flex min-h-14 flex-1 flex-col">
        <ConnectorSearch search={search} onSearchChange={onSearchChange} />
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
            role="list"
            aria-label={t(($) => {
              return $.chat.connectors.title;
            })}
            className="flex min-h-0 flex-1 flex-col overflow-y-auto pb-2"
          >
            {children}
          </div>
        )}
        <div className="mx-3 shrink-0 border-t border-border/50" />
      </div>
      <ConnectionSetupActions
        onOpenAddDialog={onOpenAddDialog}
        onOpenComputerUse={onOpenComputerUse}
      />
      {footer}
    </div>
  );
}
