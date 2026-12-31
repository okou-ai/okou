import { sidebarRouter } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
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
import { builtinPollingOAuthDeviceAuthSlug$ } from "../../signals/okou-page/settings/connectors.ts";
import { DirectoryRow } from "./workspace-directory-row.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { customConnectorTarget } from "./components/settings/custom-connector-display.ts";
import {
  directoryAccounts$,
  builtinDirectoryAccounts$,
} from "../../signals/okou-page/workspace-directory.ts";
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

function AccountSummary({ target }: { readonly target: string }) {
  const { t } = useTranslation();
  const label = useConnectorAccountLabel();
  const accounts = useLastResolved(
    target.startsWith("builtin:")
      ? builtinDirectoryAccounts$
      : directoryAccounts$,
  )?.get(target);
  return accounts?.[0] ? (
    <span className="flex min-w-0 items-center gap-1">
      <span className="truncate">{label(accounts[0])}</span>
      {accounts.length > 1 && (
        <span className="shrink-0 rounded bg-nested-fill px-1 text-xs">
          +{accounts.length - 1}
        </span>
      )}
    </span>
  ) : (
    <>
      {t(($) => {
        return $.connectors.accounts.connected;
      })}
    </>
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
  const pageSignal = useGet(pageSignal$);
  const page = sidebarRouter.useSignal() ?? pageSignal;
  const permissions = useSet(manageWorkspacePermissions$);
  const manage = useSet(manageWorkspaceConnector$);
  const { accountConnectHandlers, connecting, reconnect } =
    useBuiltinConnectorConnectHandlers(page);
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
  return (
    <DirectoryRow
      title={connector.label}
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      disabled={busy}
      onClick={() => {
        if (needsReconnect) {
          reconnect(connector, account);
        } else {
          manageAccounts();
        }
      }}
      subtitle={
        needsReconnect ? (
          <span className="flex items-center gap-1 text-amber-600 dark:text-amber-400">
            <CircleAlert size={13} />
            {t(($) => {
              return $.connectors.actions.reconnect;
            })}
          </span>
        ) : (
          <AccountSummary target={"builtin:" + connector.slug} />
        )
      }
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
  const pageSignal = useGet(pageSignal$);
  const page = sidebarRouter.useSignal() ?? pageSignal;
  const manage = useSet(manageWorkspaceCustomConnector$);
  const { launch, connecting } = useCustomConnectorAccountConnect(page);
  const canEdit = canEditCustomConnector(connector);
  const connect = () => {
    launch(connector, { kind: "add" });
  };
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
      subtitle={
        <>
          {t(($) => {
            return connector.kind === "mcp"
              ? $.connectors.custom.mcpType
              : $.connectors.custom.create.httpType;
          })}{" "}
          · {customConnectorTarget(connector)}
        </>
      }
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
