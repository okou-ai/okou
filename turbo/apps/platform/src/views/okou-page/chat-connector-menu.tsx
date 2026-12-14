import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import type { ComponentProps, ReactNode } from "react";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountExternalIdentity } from "@okouai/api-contracts/validators/connector-accounts";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { ChevronRight, SlidersHorizontal, Users } from "lucide-react";
import {
  Button,
  cn,
  Input,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { connectorAccountTargetKey } from "../../signals/okou-page/connector-accounts.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import { AccountPolicyControl } from "./components/settings/connector-account-policy-control.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { ComposerConnectorMenuShell } from "./composer-connector-menu-shell.tsx";

function ChatAccountChoiceRow({
  account,
  policyControl,
}: {
  readonly account: ConnectorAccountConnection;
  readonly policyControl?: ReactNode;
}) {
  const { t } = useTranslation();
  const name = useConnectorAccountLabel()(account);
  const identity = connectorAccountExternalIdentity(account);
  return (
    <div className="flex items-center gap-2 rounded-md px-2 py-2 hover:bg-state-hover">
      <div className="min-w-0 flex-1">
        <span className="block truncate text-sm">{name}</span>
        {identity && identity !== name && (
          <span className="block truncate text-xs text-muted-foreground">
            {identity}
          </span>
        )}
        {account.connectionStatus !== "connected" && (
          <span className="block truncate text-xs text-muted-foreground">
            {t(($) => {
              return $.connectors.accounts.reconnectRequired;
            })}
          </span>
        )}
      </div>
      {policyControl}
    </div>
  );
}

function ChatAccountChoices({
  signals,
  entry,
}: {
  readonly signals: ComposerSignals;
  readonly entry: MemberConnectorOverviewEntry;
}) {
  const { t } = useTranslation();
  const accounts = signals.connector.chatAccess;
  const policySettings = useGet(accounts.policySettings$);
  const policies = useLastLoadable(accounts.policies$);
  const list = useLoadable(accounts.list.accounts$);
  const previous = useLastResolved(accounts.list.accounts$);
  const search = useGet(accounts.list.search$);
  const setSearch = useSet(accounts.list.setSearch$);
  const [loadingMore, loadMore] = useLoadableSet(accounts.list.loadMore$);
  const signal = useGet(pageSignal$);
  const page =
    list.state === "hasData"
      ? list.data
      : list.state === "loading"
        ? previous
        : undefined;
  const rows = (page?.connections ?? []).filter((account) => {
    return entry.accounts.some((candidate) => {
      return candidate.connectionId === account.id;
    });
  });
  return (
    <>
      {(entry.accounts.length > 6 || search) && (
        <div className="px-3 pb-2">
          <Input
            value={search}
            aria-label={t(($) => {
              return $.connectors.accounts.find;
            })}
            placeholder={t(($) => {
              return $.connectors.accounts.find;
            })}
            onChange={(event) => {
              setSearch(event.currentTarget.value, signal);
            }}
          />
        </div>
      )}
      <div className="px-1">
        {rows.map((account) => {
          return (
            <ChatAccountChoiceRow
              key={account.id}
              account={account}
              policyControl={
                policySettings && policies.state === "hasData" ? (
                  <AccountPolicyControl
                    account={account}
                    policy={policies.data?.find((policy) => {
                      return policy.connectionId === account.id;
                    })}
                    updatePolicy$={policySettings.updatePolicy$}
                  />
                ) : undefined
              }
            />
          );
        })}
      </div>
      {list.state === "loading" && !page && (
        <LoadingSkeleton
          label={t(($) => {
            return $.connectors.accounts.loading;
          })}
          variant="rows"
          className="px-3 py-2"
        />
      )}
      {list.state === "hasError" && (
        <p className="px-3 py-2 text-sm text-muted-foreground">
          {t(($) => {
            return $.connectors.accounts.accountsUnavailable;
          })}
        </p>
      )}
      {policies.state === "hasError" && (
        <p role="alert" className="px-3 py-2 text-sm text-destructive">
          {t(($) => {
            return $.connectorChatAccess.memberPolicyLoadFailed;
          })}
        </p>
      )}
      {page?.nextCursor && (
        <Button
          variant="ghost"
          disabled={loadingMore.state === "loading"}
          onClick={() => {
            detach(loadMore(signal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.connectors.accounts.loadMore;
          })}
        </Button>
      )}
    </>
  );
}

function ConnectorLabel({ entry }: Pick<ConnectorEntryProps, "entry">) {
  return (
    <>
      {entry.target.kind === "builtin" ? (
        <ConnectorIcon icon={entry.icon ?? undefined} size={20} />
      ) : (
        <CustomConnectorIcon
          id={entry.target.customConnectorId}
          displayName={entry.label}
          size={20}
        />
      )}
      <span className="min-w-0 flex-1 truncate text-sm">{entry.label}</span>
    </>
  );
}

function ConnectorOverviewRow({ signals, entry }: ConnectorEntryProps) {
  const { t } = useTranslation();
  const target = useGet(signals.connector.chatAccess.target$);
  const anchor = useGet(signals.connector.chatAccess.anchor$);
  const openTarget = useSet(signals.connector.chatAccess.openTarget$);
  const closeTarget = useSet(signals.connector.chatAccess.closeTarget$);
  const openRowRef = useSet(signals.connector.chatAccess.openRowRef$);
  const signal = useGet(pageSignal$);
  const open =
    target !== null &&
    connectorAccountTargetKey(target.target) ===
      connectorAccountTargetKey(entry.target);
  return (
    <Popover
      open={open}
      onOpenChange={(nextOpen, details) => {
        if (nextOpen) {
          openTarget(entry, details.trigger?.getBoundingClientRect(), signal);
        } else if (open) {
          closeTarget();
        }
      }}
    >
      <PopoverTrigger
        ref={open ? openRowRef : undefined}
        className="flex w-full items-center gap-2.5 rounded-md px-2 py-2 text-left hover:bg-state-hover data-popup-open:bg-gray-50"
      >
        <ConnectorLabel entry={entry} />
        {entry.accounts.length > 1 && (
          <span className="shrink-0 text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.connectorChatAccess.totalAccounts;
              },
              { value: entry.accounts.length },
            )}
          </span>
        )}
        <ChevronRight size={14} className="shrink-0 text-muted-foreground" />
      </PopoverTrigger>
      <PopoverContent
        anchor={anchor}
        side="right"
        align="start"
        sideOffset={8}
        collisionAvoidance={{ fallbackAxisSide: "end" }}
        aria-label={entry.label}
        className="flex max-h-[min(25rem,var(--available-height))] w-88 max-w-[var(--available-width)] flex-col overflow-hidden p-0"
      >
        {open && <ChatConnectorAccountPanel signals={signals} entry={entry} />}
      </PopoverContent>
    </Popover>
  );
}

function ChatConnectorOverviewList({
  signals,
  entries,
  inline,
}: {
  readonly inline?: boolean;
  readonly signals: ComposerSignals;
  readonly entries: readonly MemberConnectorOverviewEntry[];
}) {
  return (
    <div className="p-1">
      {entries.map((entry) => {
        return (
          <div role="listitem" key={connectorAccountTargetKey(entry.target)}>
            {inline ? (
              <div className="@container grid grid-cols-[minmax(0,1fr)_auto] items-center">
                <ManageAccountsButton inline signals={signals} entry={entry} />
                <PermissionsButton inline signals={signals} entry={entry} />
              </div>
            ) : (
              <ConnectorOverviewRow signals={signals} entry={entry} />
            )}
          </div>
        );
      })}
    </div>
  );
}

interface ConnectorEntryProps {
  readonly signals: ComposerSignals;
  readonly entry: MemberConnectorOverviewEntry;
  readonly inline?: boolean;
}

export function PermissionsAction({
  label,
  inline,
  ...props
}: ComponentProps<typeof Button> & {
  readonly label: string;
  readonly inline?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Button
      variant="quiet"
      size={inline ? "xs" : "default"}
      className={
        inline
          ? "col-start-2 row-start-1 gap-1.5 px-2 text-xs font-normal"
          : "w-full justify-start px-2 font-normal text-foreground"
      }
      aria-label={
        inline
          ? t(
              ($) => {
                return $.connectors.permissions.title;
              },
              { connector: label },
            )
          : undefined
      }
      {...props}
    >
      <SlidersHorizontal
        aria-hidden
        className={cn(
          "text-muted-foreground",
          inline && "hidden @[340px]:block",
        )}
      />
      {t(($) => {
        return $.connectorChatAccess.permissions;
      })}
    </Button>
  );
}

function PermissionsButton({ signals, entry, inline }: ConnectorEntryProps) {
  const permissions = useSet(signals.connector.chatAccess.setPermissions$);
  const setPopoverOpen = useSet(signals.connector.setPopoverOpen$);
  const { target, label } = entry;
  if (target.kind !== "builtin" || !entry.hasPermissions) {
    return null;
  }
  return (
    <PermissionsAction
      label={label}
      inline={inline}
      disabled={!entry.accounts.length}
      onClick={(event) => {
        permissions({
          target,
          label,
          trigger: inline ? event.currentTarget : undefined,
        });
        if (!inline) {
          setPopoverOpen(false);
        }
      }}
    />
  );
}

function ManageAccountsButton({ signals, entry, inline }: ConnectorEntryProps) {
  const { t } = useTranslation();
  const [openingAccountManager, openAccountManager] = useLoadableSet(
    signals.connector.openAccountManager$,
  );
  const signal = useGet(pageSignal$);
  const count = entry.accounts.length;
  return (
    <Button
      variant="quiet"
      size={inline ? "lg" : "default"}
      className={cn(
        "justify-start px-2 font-normal text-foreground",
        inline ? "min-w-0 gap-2 text-left" : "w-full",
      )}
      pending={openingAccountManager.state === "loading"}
      onClick={(event) => {
        detach(
          openAccountManager(
            entry.target,
            inline ? event.currentTarget : undefined,
            signal,
          ),
          Reason.DomCallback,
        );
      }}
    >
      {inline ? (
        <>
          <ConnectorLabel entry={entry} />
          <span className="flex shrink-0 items-center gap-1.5 text-xs">
            <Users
              aria-hidden
              className="hidden text-muted-foreground @[340px]:block"
            />
            {count
              ? t(
                  ($) => {
                    return $.connectorChatAccess.sidebarAccounts;
                  },
                  { count },
                )
              : t(($) => {
                  return $.chat.connectors.directory.detailAccounts;
                })}
          </span>
        </>
      ) : (
        <>
          <Users aria-hidden className="text-muted-foreground" />
          <span className="truncate">
            {t(($) => {
              return $.connectorChatAccess.manageAccounts;
            })}
          </span>
        </>
      )}
    </Button>
  );
}

function ChatConnectorOverviewRetry({
  signals,
  failed,
}: {
  readonly signals: ComposerSignals;
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  const retry = useSet(signals.connector.chatAccess.retry$);
  if (!failed) {
    return null;
  }
  return (
    <div role="listitem">
      <Button
        variant="quiet"
        onClick={() => {
          retry();
        }}
      >
        {t(($) => {
          return $.chat.errors.recovery.tryAgain;
        })}
      </Button>
    </div>
  );
}

function ChatConnectorAccountPanel({ signals, entry }: ConnectorEntryProps) {
  return (
    <>
      <div className="shrink-0 border-b border-border/50 px-3 py-3">
        <p className="truncate text-sm font-medium">{entry.label}</p>
      </div>
      <div
        role="group"
        aria-label={entry.label}
        className="min-h-0 flex-1 overflow-y-auto py-2"
      >
        <ChatAccountChoices signals={signals} entry={entry} />
      </div>
      <div className="flex shrink-0 flex-col border-t border-border/50 p-1">
        <PermissionsButton signals={signals} entry={entry} />
        <ManageAccountsButton signals={signals} entry={entry} />
      </div>
    </>
  );
}

function useConnectorOverview(signals: ComposerSignals) {
  const { t } = useTranslation();
  const accounts = signals.connector.chatAccess;
  const overview = useLoadable(accounts.overview$);
  const notifications = useLoadable(accounts.notifications$);
  const failed =
    overview.state === "hasError" || notifications.state === "hasError";
  const previous = useLastResolved(accounts.overview$);
  const entries =
    overview.state === "hasData" ? overview.data : (previous ?? []);
  const loading = overview.state === "loading" && !previous;
  const error = failed
    ? t(($) => {
        return $.connectors.accounts.accountsUnavailable;
      })
    : undefined;
  return { entries, loading, failed, error };
}

export function SidebarConnectors({
  signals,
  search,
}: {
  readonly signals: ComposerSignals;
  readonly search: string;
}) {
  const { t } = useTranslation();
  const { entries, loading, failed, error } = useConnectorOverview(signals);
  const term = search.trim().toLocaleLowerCase();
  const permissionMatch = t(($) => {
    return $.connectorChatAccess.permissions;
  })
    .toLocaleLowerCase()
    .includes(term);
  const filtered = entries.filter((entry) => {
    return (
      entry.label.toLocaleLowerCase().includes(term) ||
      (permissionMatch &&
        entry.target.kind === "builtin" &&
        entry.hasPermissions)
    );
  });
  return (
    <>
      {error && (
        <p role="alert" className="text-sm text-destructive">
          {error}
        </p>
      )}
      {loading ? (
        <LoadingSkeleton
          label={t(($) => {
            return $.connectors.accounts.loading;
          })}
          count={2}
        />
      ) : (
        <div
          role="list"
          aria-label={t(($) => {
            return $.chat.connectors.title;
          })}
        >
          <ChatConnectorOverviewRetry signals={signals} failed={failed} />
          <ChatConnectorOverviewList
            inline
            signals={signals}
            entries={filtered}
          />
        </div>
      )}
      {!loading && !failed && filtered.length === 0 && (
        <p className="break-words px-2 py-3 text-sm text-muted-foreground">
          {term
            ? t(
                ($) => {
                  return $.connectors.catalog.empty.search;
                },
                { search },
              )
            : t(($) => {
                return $.connectors.catalog.empty.connected;
              })}
        </p>
      )}
    </>
  );
}

export function ChatConnectorMenu({
  signals,
  footer,
  onOpenAddDialog,
}: {
  readonly signals: ComposerSignals;
  readonly footer: ReactNode;
  readonly onOpenAddDialog: () => void;
}) {
  const { entries, loading, failed, error } = useConnectorOverview(signals);
  const ui = useGet(signals.connector.connectorUiState$);
  const searchConnectors = useSet(signals.connector.searchConnectors$);
  const setComputerUseDownloadDialogOpen = useSet(
    signals.computer.setComputerUseDownloadDialogOpen$,
  );
  const filtered = ui.popoverSearch.trim()
    ? entries.filter((entry) => {
        return entry.label
          .toLowerCase()
          .includes(ui.popoverSearch.toLowerCase());
      })
    : entries;
  return (
    <ComposerConnectorMenuShell
      loading={loading}
      error={error}
      search={ui.popoverSearch}
      onSearchChange={searchConnectors}
      onOpenAddDialog={onOpenAddDialog}
      onOpenComputerUse={() => {
        setComputerUseDownloadDialogOpen(true);
      }}
      footer={footer}
      contentKey={`overview:${ui.popoverSearch}`}
    >
      <ChatConnectorOverviewRetry signals={signals} failed={failed} />
      <ChatConnectorOverviewList signals={signals} entries={filtered} />
    </ComposerConnectorMenuShell>
  );
}
