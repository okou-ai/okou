import { SIDEBAR_MENU_REVEAL_CLASS } from "./sidebar-surface.ts";
import type { ReactNode } from "react";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { CircleAlert, Ellipsis } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { builtinPollingOAuthDeviceAuthSlug$ } from "../../signals/okou-page/settings/connectors.ts";
import { DirectoryRow, RowDetail } from "./workspace-directory-row.tsx";
import { accountText } from "./workspace-directory-text.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { builtinDirectoryAccounts$ } from "../../signals/okou-page/workspace-directory.ts";
import {
  manageWorkspaceConnector$,
  manageWorkspaceCustomConnector$,
  manageWorkspacePermissions$,
} from "../../signals/okou-page/workspace-connector-picker.ts";
import { canEditCustomConnector } from "../../signals/okou-page/settings/custom-connectors.ts";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import { useBuiltinConnectorConnectHandlers } from "./connector-account-dialogs.tsx";
import { launchConnectorConnect } from "./components/settings/launch-connector-connect.ts";
import { useCustomConnectorAccountConnect } from "./components/settings/custom-connectors-panel.tsx";

// The synced directory already knows which accounts stopped working, so the
// list can say so without inspecting account defaults.
function useAccountSummary(slug: string) {
  const label = useConnectorAccountLabel();
  const rows =
    useLastResolved(builtinDirectoryAccounts$)?.get("builtin:" + slug) ?? [];
  const accounts = rows.map((row) => {
    return { id: row.id, name: label(row), broken: row.needsReconnect };
  });
  const broken = accounts.find((account) => {
    return account.broken;
  });
  return { accounts, broken, shown: broken ?? accounts[0] };
}

function ReconnectLabel() {
  const { t } = useTranslation();
  return (
    <span className="inline-flex shrink-0 items-center gap-1 text-amber-700 dark:text-amber-400">
      <CircleAlert className="size-3.5!" aria-hidden />
      {t(($) => {
        return $.connectors.actions.reconnect;
      })}
    </span>
  );
}

function MoreCount({ count }: { readonly count: number }) {
  return (
    <span className="rounded bg-nested-fill px-1 tabular-nums">+{count}</span>
  );
}

function ConnectorMenu({
  name,
  children,
}: {
  readonly name: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            iconSize="md"
            className={SIDEBAR_MENU_REVEAL_CLASS}
            highlightWhenOpen
            aria-label={t(
              ($) => {
                return $.appShell.sidebar.workspace.more;
              },
              { name },
            )}
          />
        }
      >
        <Ellipsis aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">{children}</DropdownMenuContent>
    </DropdownMenu>
  );
}

export function BuiltinConnectorRow({
  connector,
}: {
  readonly connector: PlatformConnectorCatalogStatusItem;
}) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const permissions = useSet(manageWorkspacePermissions$);
  const manage = useSet(manageWorkspaceConnector$);
  const { accountConnectHandlers, connecting, reconnect } =
    useBuiltinConnectorConnectHandlers();
  const polling = useGet(builtinPollingOAuthDeviceAuthSlug$);
  const busy = connecting || polling === connector.slug;
  const account = connector.connection;
  const needsReconnect =
    account &&
    (connector.scopeMismatch ||
      connector.connectionStatus === "reconnect-required");
  const manageAccounts = () => {
    manage(connector, page);
  };
  const { accounts, broken, shown } = useAccountSummary(connector.slug);
  const warn = Boolean(needsReconnect || broken);
  const connected = t(($) => {
    return $.connectors.accounts.connected;
  });
  return (
    <DirectoryRow
      title={connector.label}
      description={[
        warn &&
          t(($) => {
            return $.connectors.actions.reconnect;
          }),
        ...(accounts.length
          ? accounts.map(({ name }) => {
              return name;
            })
          : [connected]),
      ]
        .filter(Boolean)
        .join(" · ")}
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      disabled={busy}
      onClick={() => {
        if (needsReconnect) {
          reconnect(connector, account);
        } else {
          manageAccounts();
        }
      }}
      detail={
        warn ? (
          <span className="flex items-center gap-1">
            <ReconnectLabel />
            {shown && (
              <>
                <span aria-hidden>·</span>
                <span className="min-w-0 truncate">{shown.name}</span>
              </>
            )}
          </span>
        ) : shown ? (
          accountText(shown.name)
        ) : (
          connected
        )
      }
      detailEnd={
        accounts.length > 1 && <MoreCount count={accounts.length - 1} />
      }
      details={accounts.map((account) => {
        return (
          <RowDetail key={account.id}>
            <span className="min-w-0">{account.name}</span>
            {account.broken && <ReconnectLabel />}
          </RowDetail>
        );
      })}
      hasMore={accounts.length > 1}
      actions={
        <ConnectorMenu name={connector.label}>
          {needsReconnect && (
            <DropdownMenuItem onClick={manageAccounts}>
              {t(($) => {
                return $.connectors.accounts.manage;
              })}
            </DropdownMenuItem>
          )}
          <DropdownMenuItem
            disabled={busy}
            onClick={() => {
              launchConnectorConnect({
                connector,
                ...accountConnectHandlers(connector),
              });
            }}
          >
            {t(($) => {
              return $.connectors.accounts.addAccount;
            })}
          </DropdownMenuItem>
          {connector.permissionSummary.hasPermissions && (
            <DropdownMenuItem
              onClick={() => {
                permissions(connector.slug);
              }}
            >
              {t(($) => {
                return $.connectorChatAccess.permissions;
              })}
            </DropdownMenuItem>
          )}
        </ConnectorMenu>
      }
    />
  );
}

export function CustomConnectorRow({
  connector,
  saved,
}: {
  readonly connector: CustomConnectorResponse;
  readonly saved: boolean | undefined;
}) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const manage = useSet(manageWorkspaceCustomConnector$);
  const { launch, connecting } = useCustomConnectorAccountConnect();
  const canEdit = canEditCustomConnector(connector);
  const connect = () => {
    launch(connector, { kind: "add" });
  };
  const type = t(($) => {
    return connector.kind === "mcp"
      ? $.connectors.custom.mcpType
      : $.connectors.custom.create.httpType;
  });
  const targets =
    connector.kind === "mcp" ? [connector.endpoint] : connector.prefixTemplates;
  // The protocol is the same for every row; start where they differ.
  const shortTarget = targets[0]
    ?.replace(/^https?:\/\//u, "")
    .replace(/\/$/u, "");
  return (
    <DirectoryRow
      title={connector.displayName}
      icon={
        <CustomConnectorIcon
          id={connector.id}
          iconDataUrl={connector.iconDataUrl}
          displayName={connector.displayName}
          size={20}
        />
      }
      description={[type, ...targets].join(" · ")}
      detail={[type, shortTarget].filter(Boolean).join(" · ")}
      detailEnd={targets.length > 1 && <MoreCount count={targets.length - 1} />}
      details={
        <>
          <RowDetail>{type}</RowDetail>
          {targets.map((target) => {
            return <RowDetail key={target}>{target}</RowDetail>;
          })}
        </>
      }
      hasMore={targets.length > 1}
      disabled={saved === undefined || connecting}
      onClick={() => {
        if (saved) {
          manage(connector, "accounts", page);
        } else {
          connect();
        }
      }}
      actions={
        (saved || canEdit) && (
          <ConnectorMenu name={connector.displayName}>
            {saved && (
              <DropdownMenuItem disabled={connecting} onClick={connect}>
                {t(($) => {
                  return $.connectors.accounts.addAccount;
                })}
              </DropdownMenuItem>
            )}
            {canEdit && (
              <DropdownMenuItem
                onClick={() => {
                  manage(connector, "edit", page);
                }}
              >
                {t(($) => {
                  return $.connectors.actions.edit;
                })}
              </DropdownMenuItem>
            )}
            {connector.access?.owner && (
              <>
                <DropdownMenuItem
                  onClick={() => {
                    manage(connector, "share", page);
                  }}
                >
                  {t(($) => {
                    return $.artifacts.actions.share;
                  })}
                </DropdownMenuItem>
                <DropdownMenuItem
                  className="text-destructive focus:text-destructive"
                  onClick={() => {
                    manage(connector, "delete", page);
                  }}
                >
                  {t(($) => {
                    return $.connectors.actions.delete;
                  })}
                </DropdownMenuItem>
              </>
            )}
          </ConnectorMenu>
        )
      }
    />
  );
}
