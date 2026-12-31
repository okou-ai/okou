import { pageSignal$ } from "../../signals/page-signal.ts";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import {
  googleCalendarRecoveryTarget$,
  cancelGoogleCalendarRecovery$,
} from "../../signals/workflows-page/google-calendar-recovery.ts";
import {
  accountMutationIntent,
  type ConnectorAccountConnectMode,
  builtinAccountConnectDialog$,
  builtinAccountManager$,
  closeBuiltinAccountConnectDialog$,
  closeBuiltinAccountManager$,
  connectorAccountDialogsOpen$,
  openBuiltinAccountConnectDialog$,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { withMemberAccount } from "../../signals/external/connectors.ts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectBuiltinConnectorNoAuthAndContinue$,
  connectBuiltinConnectorOAuthAuthCodeAndContinue$,
} from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { ConnectorAccountManagerDialog } from "./components/settings/connector-account-manager-dialog.tsx";
import { ConnectorAccountNameDialog } from "./components/settings/connector-account-name-dialog.tsx";
import { CustomAccountDialogs } from "./components/settings/custom-connectors-panel.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import {
  launchConnectorConnect,
  type ConnectorConnectHandlers,
} from "./components/settings/launch-connector-connect.ts";

export function useBuiltinConnectorConnectHandlers(ownerSignal?: AbortSignal) {
  const openAccountConnect = useSet(openBuiltinAccountConnectDialog$);
  const recovery = useGet(googleCalendarRecoveryTarget$);
  const [browserAuth, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  );
  const [noAuth, connectNoAuth] = useLoadableSet(
    connectBuiltinConnectorNoAuthAndContinue$,
  );
  const pageSignal = useGet(pageSignal$);
  const signal = ownerSignal ?? pageSignal;

  const accountConnectHandlers = (
    connector: PlatformConnectorCatalogStatusItem,
    mode: ConnectorAccountConnectMode = { kind: "add" },
  ): ConnectorConnectHandlers => {
    const origin =
      recovery &&
      connector.slug === "google-calendar" &&
      mode.kind === "reconnect"
        ? ({ kind: "google-calendar-recovery" } as const)
        : ({ kind: "account", mode } as const);
    const options = {
      account: accountMutationIntent(mode),
      connectorLabel: connector.label,
    };
    return {
      openModal: () => {
        openAccountConnect(connector, mode);
      },
      connectBrowserAuth: async (authMethod) => {
        await connect(
          {
            connectorSlug: connector.slug,
            method: authMethod,
            options: {
              ...options,
              connectorIcon: connector.icon,
              displayAccount:
                mode.kind === "reconnect" ? mode.account : undefined,
            },
            origin,
          },
          signal,
        );
      },
      connectNoAuth: async (authMethod) => {
        await connectNoAuth(
          {
            connectorSlug: connector.slug,
            authMethod,
            options,
            origin,
          },
          signal,
        );
      },
    };
  };

  const reconnect = (
    connector: PlatformConnectorCatalogStatusItem,
    account: ConnectorAccountConnection,
  ) => {
    const selected = withMemberAccount(connector, account);
    launchConnectorConnect({
      connector: selected,
      ...accountConnectHandlers(selected, {
        kind: "reconnect",
        account,
        connectionId: account.id,
        authMethod: account.authMethod,
      }),
    });
  };

  return {
    reconnect,
    accountConnectHandlers,
    connecting: browserAuth.state === "loading" || noAuth.state === "loading",
  };
}

function BuiltinAccountConnectDialog() {
  const accountConnect = useGet(builtinAccountConnectDialog$);
  const accountLabel = useConnectorAccountLabel();
  const recovery = useGet(googleCalendarRecoveryTarget$);
  const cancel = useSet(cancelGoogleCalendarRecovery$);
  const closeAccountConnect = useSet(closeBuiltinAccountConnectDialog$);
  return accountConnect ? (
    <ConnectModal
      item={accountConnect.connector}
      accountMode={accountConnect.mode}
      accountLabel={
        accountConnect.mode.kind === "reconnect" && accountConnect.mode.account
          ? accountLabel(accountConnect.mode.account)
          : undefined
      }
      accountOptions={{ account: accountMutationIntent(accountConnect.mode) }}
      onClose={recovery ? cancel : closeAccountConnect}
      origin={
        recovery
          ? { kind: "google-calendar-recovery" }
          : { kind: "account", mode: accountConnect.mode }
      }
    />
  ) : null;
}

function BuiltinAccountManagerDialog() {
  const connector = useGet(builtinAccountManager$);
  const closeAccountManager = useSet(closeBuiltinAccountManager$);
  const recovery = useGet(googleCalendarRecoveryTarget$);
  const cancel = useSet(cancelGoogleCalendarRecovery$);
  const { accountConnectHandlers, reconnect } =
    useBuiltinConnectorConnectHandlers();
  if (!connector) {
    return null;
  }
  return (
    <ConnectorAccountManagerDialog
      target={{ kind: "builtin", connectorSlug: connector.slug }}
      connectorLabel={connector.label}
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      onClose={recovery ? cancel : closeAccountManager}
      onAdd={
        recovery
          ? undefined
          : () => {
              const added = withMemberAccount(connector, null);
              launchConnectorConnect({
                connector: added,
                ...accountConnectHandlers(added),
              });
            }
      }
      onReconnect={(account) => {
        reconnect(connector, account);
      }}
    />
  );
}

export function ConnectorAccountDialogs() {
  const open = useGet(connectorAccountDialogsOpen$);
  if (!open) {
    return null;
  }
  return (
    <>
      <BuiltinAccountConnectDialog />
      <BuiltinAccountManagerDialog />
      <CustomAccountDialogs />
      <ConnectorAccountNameDialog />
    </>
  );
}
