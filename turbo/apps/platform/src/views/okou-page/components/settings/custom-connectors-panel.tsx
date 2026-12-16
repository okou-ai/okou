import {
  AccessBadge,
  CustomConnectorShareDialog,
} from "./custom-connector-share-dialog.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { EllipsisVertical } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  surfaceVariants,
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@okouai/ui";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  canEditCustomConnector,
  openCustomConnectorShare$,
  customConnectorDialog$,
  openCustomConnectorDeleteDialog$,
  openCustomConnectorEditDialog$,
} from "../../../../signals/okou-page/settings/custom-connectors.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { CustomConnectorIcon } from "./custom-connector-icon.tsx";
import { CustomConnectorCreateDialog } from "./custom-connector-create-dialog.tsx";
import { CustomConnectorConnectDialog } from "./custom-connector-connect-dialog.tsx";
import { CustomConnectorDeleteConfirm } from "./custom-connector-delete-confirm.tsx";

import { customConnectorTarget } from "./custom-connector-display.ts";
import { connectedConnectorTargetKeys$ } from "../../../../signals/okou-page/connector-accounts.ts";
import { ConnectorAccountManagerDialog } from "./connector-account-manager-dialog.tsx";
import {
  ConnectorMembershipText,
  connectorInventoryStatus,
  type ConnectorInventoryStatus,
} from "./connector-card.tsx";
import {
  accountMutationIntent,
  closeCustomAccountManager$,
  customAccountConnectDialog$,
  customAccountManager$,
  openCustomAccountConnectDialog$,
  openCustomAccountManager$,
  type ConnectorAccountConnectMode,
} from "../../../../signals/okou-page/settings/connector-account-dialogs.ts";
import { focusCreatedDirectoryConnector$ } from "../../../../signals/okou-page/settings/connector-directory-route.ts";
import { connectCustomConnectorAuthorizationAndContinue$ } from "../../../../signals/okou-page/settings/connector-connect-continuation.ts";

function useCustomConnectorAccountConnect() {
  const [connection, connectAuthorization] = useLoadableSet(
    connectCustomConnectorAuthorizationAndContinue$,
  );
  const openAccountConnect = useSet(openCustomAccountConnectDialog$);
  const closeAccountManager = useSet(closeCustomAccountManager$);
  const signal = useGet(pageSignal$);

  const launch = (
    connector: CustomConnectorResponse,
    mode: ConnectorAccountConnectMode,
    options?: { readonly closeManager?: boolean },
  ) => {
    if (connector.authMode === "oauth" || connector.authMode === "automatic") {
      if (options?.closeManager) {
        closeAccountManager();
      }
      detach(
        connectAuthorization(
          {
            connector,
            account: accountMutationIntent(mode),
            origin: { kind: "account", mode },
          },
          signal,
        ),
        Reason.DomCallback,
      );
      return;
    }
    openAccountConnect(connector, mode);
  };

  return { launch, connecting: connection.state === "loading" };
}

function CustomConnectorActions({
  onShare,
  onEdit,
  onDelete,
}: {
  readonly onEdit: () => void;
  readonly onShare?: () => void;
  readonly onDelete?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="absolute bottom-2 right-2 z-20">
      <DropdownMenu>
        <DropdownMenuTrigger
          render={
            <Button
              showTooltip
              variant="ghost"
              size="icon"
              className="h-7 w-7 shrink-0 rounded-lg text-muted-foreground hover:text-foreground"
              aria-label={t(($) => {
                return $.connectors.custom.moreOptions;
              })}
            />
          }
        >
          <EllipsisVertical size={14} />
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-44">
          <DropdownMenuItem onClick={onEdit}>
            {t(($) => {
              return $.connectors.actions.edit;
            })}
          </DropdownMenuItem>
          {onShare && (
            <DropdownMenuItem onClick={onShare}>
              {t(($) => {
                return $.artifacts.actions.share;
              })}
            </DropdownMenuItem>
          )}
          {onDelete && (
            <DropdownMenuItem
              onClick={onDelete}
              className="text-destructive focus:text-destructive"
            >
              {t(($) => {
                return $.connectors.actions.delete;
              })}
            </DropdownMenuItem>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}

function CustomConnectorRow({
  connector,
  connecting,
  isAdmin,
  onConnect,
  onEdit,
  onDelete,
  hasAccounts,
  inventoryStatus,
  onManageAccounts,
}: {
  readonly connector: CustomConnectorResponse;
  readonly isAdmin: boolean;
  readonly onConnect: () => void;
  readonly onEdit: () => void;
  readonly onDelete: () => void;
  readonly hasAccounts: boolean;
  readonly inventoryStatus: ConnectorInventoryStatus;
  readonly onManageAccounts: () => void;
  readonly connecting: boolean;
}) {
  const { t } = useTranslation();
  const open = useSet(openCustomConnectorShare$);
  const share = () => {
    return open(connector);
  };
  const access = connector.access;
  const canEdit = canEditCustomConnector(connector, isAdmin);
  const focusCreated = useSet(focusCreatedDirectoryConnector$);
  const canActivate = inventoryStatus === "ready";
  const connectorType =
    connector.kind === "mcp"
      ? t(($) => {
          return $.connectors.custom.mcpType;
        })
      : t(($) => {
          return $.connectors.custom.create.httpType;
        });

  // Keep the More trigger above the whole-card action within this card.
  return (
    <div
      className="relative isolate"
      data-custom-connector-id={connector.id}
      ref={focusCreated}
      tabIndex={-1}
    >
      <div
        data-slot="connector-card"
        className={surfaceVariants({
          interactive: canActivate && !connecting,
          className: "relative flex flex-col",
        })}
      >
        {canActivate ? (
          <button
            type="button"
            disabled={connecting}
            aria-label={t(
              ($) => {
                return hasAccounts
                  ? $.connectors.accounts.managerTitle
                  : $.connectors.card.connectAria;
              },
              { connector: connector.displayName },
            )}
            className="absolute inset-0 z-10 rounded-[inherit] border-0 bg-transparent p-0 outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2"
            onClick={hasAccounts ? onManageAccounts : onConnect}
          />
        ) : null}
        <div className="flex h-14 items-center gap-2.5 px-5">
          <CustomConnectorIcon
            id={connector.id}
            iconDataUrl={connector.iconDataUrl}
            displayName={connector.displayName}
            size={20}
          />
          <span className="min-w-0 flex-1">
            <span
              data-testid="connector-card-label"
              className="block truncate text-sm font-medium text-foreground"
            >
              {connector.displayName}
            </span>
            <span className="flex min-w-0 items-center gap-1 text-xs text-muted-foreground">
              <span className="shrink-0">{connectorType}</span>
              <span aria-hidden="true">·</span>
              <span className="min-w-0 truncate font-mono text-muted-foreground/60">
                {customConnectorTarget(connector)}
              </span>
            </span>
          </span>
          {access && <AccessBadge access={access} onClick={share} />}
        </div>
        <div
          className={`flex h-11 items-center justify-between gap-2 border-t border-border/50 pl-5 ${
            canEdit ? "pr-12" : "pr-4"
          }`}
        >
          <ConnectorMembershipText
            connected={hasAccounts}
            status={inventoryStatus}
          />
          {access && access.mode !== "private" && (
            <AccessBadge roleOnly access={access} onClick={share} />
          )}
        </div>
      </div>
      {canEdit ? (
        <CustomConnectorActions
          onEdit={onEdit}
          onShare={access?.owner ? share : undefined}
          onDelete={access && !access.owner ? undefined : onDelete}
        />
      ) : null}
    </div>
  );
}

export function CustomConnectorGrid({
  connectors,
  isAdmin,
  className = "grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3",
}: {
  readonly connectors: readonly CustomConnectorResponse[];
  readonly isAdmin: boolean;
  /**
   * The grid this owns, or `contents` when the caller has a grid of its own and
   * wants these cards to sit in it beside connectors of another kind.
   */
  readonly className?: string;
}) {
  const connectedTargetsLoadable = useLastLoadable(
    connectedConnectorTargetKeys$,
  );
  const inventoryStatus = connectorInventoryStatus(
    connectedTargetsLoadable.state,
  );
  const openEdit = useSet(openCustomConnectorEditDialog$);
  const openDelete = useSet(openCustomConnectorDeleteDialog$);
  const { launch, connecting } = useCustomConnectorAccountConnect();
  const signal = useGet(pageSignal$);
  const openAccountManager = useSet(openCustomAccountManager$);

  return (
    <div className={className}>
      {connectors.map((connector) => {
        const hasAccounts =
          connectedTargetsLoadable.state === "hasData" &&
          connectedTargetsLoadable.data.has(`custom:${connector.id}`);
        return (
          <CustomConnectorRow
            key={connector.id}
            connector={connector}
            isAdmin={isAdmin}
            connecting={connecting}
            onConnect={() => {
              launch(connector, { kind: "add" });
            }}
            onEdit={() => {
              openEdit(connector);
            }}
            onDelete={() => {
              openDelete(connector);
            }}
            hasAccounts={hasAccounts}
            inventoryStatus={inventoryStatus}
            onManageAccounts={() => {
              openAccountManager(connector, signal);
            }}
          />
        );
      })}
    </div>
  );
}

export function CustomAccountDialogs({
  finalFocus,
}: {
  readonly finalFocus?: () => HTMLElement | boolean;
}) {
  const managedAccounts = useGet(customAccountManager$);
  const accountConnect = useGet(customAccountConnectDialog$);
  const closeAccountManager = useSet(closeCustomAccountManager$);
  const { launch } = useCustomConnectorAccountConnect();
  return (
    <>
      {accountConnect ? (
        <CustomConnectorConnectDialog
          connector={accountConnect.connector}
          accountMode={accountConnect.mode}
          accountOptions={{
            account: accountMutationIntent(accountConnect.mode),
          }}
          origin={{ kind: "account", mode: accountConnect.mode }}
        />
      ) : null}
      {managedAccounts ? (
        <ConnectorAccountManagerDialog
          finalFocus={finalFocus}
          target={{ kind: "custom", customConnectorId: managedAccounts.id }}
          connectorLabel={managedAccounts.displayName}
          icon={
            <CustomConnectorIcon
              id={managedAccounts.id}
              iconDataUrl={managedAccounts.iconDataUrl}
              displayName={managedAccounts.displayName}
              size={20}
            />
          }
          onClose={closeAccountManager}
          onAdd={() => {
            launch(managedAccounts, { kind: "add" }, { closeManager: true });
          }}
          onReconnect={(account) => {
            launch(
              managedAccounts,
              { kind: "reconnect", connectionId: account.id, account },
              { closeManager: true },
            );
          }}
        />
      ) : null}
    </>
  );
}

export function CustomConnectorDirectoryDialogs() {
  const dialog = useGet(customConnectorDialog$);
  return (
    <>
      {dialog.kind === "create" && <CustomConnectorCreateDialog />}
      {dialog.kind === "edit" && (
        <CustomConnectorCreateDialog connector={dialog.connector} />
      )}
      {dialog.kind === "share" && (
        <CustomConnectorShareDialog
          connector={dialog.connector}
          mode={dialog.mode}
        />
      )}
      {dialog.kind === "delete" && (
        <CustomConnectorDeleteConfirm
          id={dialog.connector.id}
          displayName={dialog.connector.displayName}
        />
      )}
      <CustomAccountDialogs />
    </>
  );
}
