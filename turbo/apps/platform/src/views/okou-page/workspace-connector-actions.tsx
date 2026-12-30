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
import { Ellipsis } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { setSidebarDrawerOpen$ } from "../../signals/okou-page/nav.ts";
import { directoryAccounts$ } from "../../signals/okou-page/workspace-directory.ts";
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

export function AccountSummary({ target }: { readonly target: string }) {
  const { t } = useTranslation();
  const label = useConnectorAccountLabel();
  const accounts = useLastResolved(directoryAccounts$)?.get(target);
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

export function BuiltinMenu({
  connector,
  inPanel = false,
}: {
  readonly connector: PlatformConnectorCatalogStatusItem;
  readonly inPanel?: boolean;
}) {
  const { t } = useTranslation();
  const page = useGet(pageSignal$);
  const drawer = useSet(setSidebarDrawerOpen$);
  const permissions = useSet(manageWorkspacePermissions$);
  const manage = useSet(manageWorkspaceConnector$);
  const { accountConnectHandlers, connecting, reconnect } =
    useBuiltinConnectorConnectHandlers();
  const account = connector.connection;
  return (
    <ConnectorMenu name={connector.label}>
      {account &&
        (connector.scopeMismatch ||
          connector.connectionStatus === "reconnect-required") && (
          <DropdownMenuItem
            disabled={connecting}
            onClick={() => {
              drawer(false);
              reconnect(connector, account);
            }}
          >
            {t(($) => {
              return $.connectors.actions.reconnect;
            })}
          </DropdownMenuItem>
        )}
      <DropdownMenuItem
        onClick={() => {
          manage(connector, page);
        }}
      >
        {t(($) => {
          return $.connectors.accounts.manage;
        })}
      </DropdownMenuItem>
      <DropdownMenuItem
        disabled={connecting}
        onClick={() => {
          drawer(false);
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
            permissions(connector.slug, inPanel);
          }}
        >
          {t(($) => {
            return $.connectorChatAccess.permissions;
          })}
        </DropdownMenuItem>
      )}
    </ConnectorMenu>
  );
}

export function CustomMenu({
  connector,
  saved,
}: {
  readonly connector: CustomConnectorResponse;
  readonly saved: boolean;
}) {
  const { t } = useTranslation();
  const page = useGet(pageSignal$);
  const drawer = useSet(setSidebarDrawerOpen$);
  const manage = useSet(manageWorkspaceCustomConnector$);
  const { launch, connecting } = useCustomConnectorAccountConnect();
  return (
    <ConnectorMenu name={connector.displayName}>
      {saved && (
        <DropdownMenuItem
          onClick={() => {
            manage(connector, "accounts", page);
          }}
        >
          {t(($) => {
            return $.connectors.accounts.manage;
          })}
        </DropdownMenuItem>
      )}
      <DropdownMenuItem
        disabled={connecting}
        onClick={() => {
          drawer(false);
          launch(connector, { kind: "add" });
        }}
      >
        {t(($) => {
          return saved
            ? $.connectors.accounts.addAccount
            : $.connectors.actions.connect;
        })}
      </DropdownMenuItem>
      {canEditCustomConnector(connector) && (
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
        <DropdownMenuItem
          onClick={() => {
            manage(connector, "share", page);
          }}
        >
          {t(($) => {
            return $.artifacts.actions.share;
          })}
        </DropdownMenuItem>
      )}
    </ConnectorMenu>
  );
}
