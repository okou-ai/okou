import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { googleCalendarRecoveryTarget$ } from "../../signals/workflows-page/google-calendar-recovery.ts";
import {
  accountMutationIntent,
  builtinAccountConnectDialog$,
  builtinAccountManager$,
  closeBuiltinAccountConnectDialog$,
  closeBuiltinAccountManager$,
  connectorAccountDialogsOpen$,
  openBuiltinAccountConnectDialog$,
  openBuiltinConnectorScopeReview$,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import {
  builtinConnectorScopeReviewCatalogItem$,
  builtinConnectorScopeReviewSelection$,
  setBuiltinConnectorScopeReviewSelection$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  connectBuiltinConnectorNoAuthAndContinue$,
  connectBuiltinConnectorOAuthAuthCodeAndContinue$,
} from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { ConnectorAccountManagerDialog } from "./components/settings/connector-account-manager-dialog.tsx";
import { ConnectorAccountNameDialog } from "./components/settings/connector-account-name-dialog.tsx";
import { CustomAccountDialogs } from "./components/settings/custom-connectors-panel.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { ScopeReviewModal } from "./components/settings/scope-review-modal.tsx";
import {
  launchConnectorConnect,
  type ConnectorConnectHandlers,
} from "./components/settings/launch-connector-connect.ts";

export function useBuiltinConnectorConnectHandlers() {
  const openAccountConnect = useSet(openBuiltinAccountConnectDialog$);
  const [browserAuth, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  );
  const [noAuth, connectNoAuth] = useLoadableSet(
    connectBuiltinConnectorNoAuthAndContinue$,
  );
  const signal = useGet(pageSignal$);

  const accountConnectHandlers = (
    connector: PlatformConnectorCatalogStatusItem,
  ): ConnectorConnectHandlers => {
    return {
      openModal: () => {
        openAccountConnect(connector, { kind: "add" });
      },
      connectBrowserAuth: async (authMethod) => {
        await connect(
          {
            connectorSlug: connector.slug,
            method: authMethod,
            options: {
              account: { intent: "add" },
              connectorLabel: connector.label,
              connectorIcon: connector.icon,
            },
            origin: { kind: "account", mode: { kind: "add" } },
          },
          signal,
        );
      },
      connectNoAuth: async (authMethod) => {
        await connectNoAuth(
          {
            connectorSlug: connector.slug,
            authMethod,
            options: {
              account: { intent: "add" },
              connectorLabel: connector.label,
            },
            origin: { kind: "account", mode: { kind: "add" } },
          },
          signal,
        );
      },
    };
  };

  return {
    accountConnectHandlers,
    connecting: browserAuth.state === "loading" || noAuth.state === "loading",
  };
}

function BuiltinAccountConnectDialog() {
  const accountConnect = useGet(builtinAccountConnectDialog$);
  const closeAccountConnect = useSet(closeBuiltinAccountConnectDialog$);
  return accountConnect ? (
    <ConnectModal
      item={accountConnect.connector}
      accountMode={accountConnect.mode}
      accountOptions={{ account: accountMutationIntent(accountConnect.mode) }}
      onClose={closeAccountConnect}
      origin={{ kind: "account", mode: accountConnect.mode }}
    />
  ) : null;
}

function BuiltinAccountManagerDialog() {
  const connector = useGet(builtinAccountManager$);
  const closeAccountManager = useSet(closeBuiltinAccountManager$);
  const openAccountConnect = useSet(openBuiltinAccountConnectDialog$);
  const openScopeReview = useSet(openBuiltinConnectorScopeReview$);
  const { accountConnectHandlers } = useBuiltinConnectorConnectHandlers();
  if (!connector) {
    return null;
  }
  return (
    <ConnectorAccountManagerDialog
      target={{ kind: "builtin", connectorSlug: connector.slug }}
      connectorLabel={connector.label}
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      onClose={closeAccountManager}
      onAdd={() => {
        launchConnectorConnect({
          connector,
          ...accountConnectHandlers(connector),
        });
      }}
      onReconnect={(account) => {
        openAccountConnect(connector, {
          kind: "reconnect",
          connectionId: account.id,
          authMethod: account.authMethod,
        });
      }}
      onReviewScopes={(account) => {
        openScopeReview({
          connectorSlug: connector.slug,
          connectionId: account.id,
          authMethod: account.authMethod,
        });
      }}
    />
  );
}

function BuiltinScopeReviewDialog() {
  const scopeReviewSelection = useGet(builtinConnectorScopeReviewSelection$);
  const setScopeReviewSelection = useSet(
    setBuiltinConnectorScopeReviewSelection$,
  );
  const openAccountConnect = useSet(openBuiltinAccountConnectDialog$);
  const catalog = useLastLoadable(builtinConnectorScopeReviewCatalogItem$);
  if (!scopeReviewSelection) {
    return null;
  }
  const connector = catalog.state === "hasData" ? catalog.data : null;
  return (
    <ScopeReviewModal
      selection={scopeReviewSelection}
      onClose={() => {
        setScopeReviewSelection(null);
      }}
      onReconnect={(selection) => {
        if (connector?.slug === selection.connectorSlug) {
          openAccountConnect(connector, {
            kind: "reconnect",
            connectionId: selection.connectionId,
            authMethod: selection.authMethod,
          });
        }
      }}
    />
  );
}

export function ConnectorAccountDialogs() {
  const open = useGet(connectorAccountDialogsOpen$);
  // Workflow recovery owns its own reconnect-only account dialog.
  const recovery = useGet(googleCalendarRecoveryTarget$);
  if (!open || recovery) {
    return null;
  }
  return (
    <>
      <BuiltinAccountConnectDialog />
      <BuiltinAccountManagerDialog />
      <BuiltinScopeReviewDialog />
      <CustomAccountDialogs />
      <ConnectorAccountNameDialog />
    </>
  );
}
