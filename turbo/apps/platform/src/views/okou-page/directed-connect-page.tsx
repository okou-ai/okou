import { ConnectorConnectionError } from "../../signals/okou-page/settings/connector-accounts.ts";
import { useGet, useSet, useLoadable, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, buttonVariants } from "@okouai/ui";
import type { CustomConnectorSlug } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { Link } from "../router/link.tsx";
import { AccountStatus } from "./components/settings/connector-account-manager-dialog.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { builtinPollingOAuthDeviceAuthSlug$ } from "../../signals/okou-page/settings/connectors.ts";
import { connectCustomConnectorAuthorizationAndContinue$ } from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { detach, Reason, isAbortError } from "../../signals/utils.ts";
import {
  connectDirectedConnector$,
  directedParams$,
  directedConnectSlug$,
  directedCustomReconnect$,
  directedConnectCustomSlug$,
  directedCustomConnector$,
  directedConnectAccountTarget$,
  directedConnector$,
  directedConnectModalKey$,
  setDirectedConnectModalKey$,
  directedConnectCustomDialogKey$,
  setDirectedConnectCustomDialogKey$,
} from "../../signals/connectors-page/directed-connect-slug.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  CONNECTOR_ICON_SIZE,
  ConnectorFlowActions,
  ConnectorFlowCard,
} from "./connector-flow-card.tsx";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { canConnectCustomDirectly } from "../../signals/okou-page/settings/custom-connectors.ts";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import {
  directedCustomReconnectDialog$,
  type CustomReconnectConnectorSignals,
} from "../../signals/connectors-page/directed-custom-reconnect.ts";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import {
  CustomConnectorConnectDialog,
  CustomReconnectDialog,
} from "./components/settings/custom-connector-connect-dialog.tsx";
import { customConnectorTarget } from "./components/settings/custom-connector-display.ts";
import { defaultCustomConnectorAccountOptions } from "../../signals/okou-page/settings/connector-account-dialogs.ts";

type ConnectAttempt =
  | { readonly state: "idle" | "loading" | "hasData" }
  | { readonly state: "hasError"; readonly error: unknown };

function useAttemptFailure(attempt: ConnectAttempt) {
  const { t } = useTranslation();
  if (attempt.state !== "hasError" || isAbortError(attempt.error)) {
    return null;
  }
  return attempt.error instanceof ConnectorConnectionError
    ? attempt.error.message
    : t(($) => {
        return $.connectors.connectDialog.errors.failed;
      });
}

interface DirectedButtonProps {
  readonly account?: ConnectorAccountConnection | null | undefined;
  readonly isConnected: boolean;
  readonly isConnecting: boolean;
  readonly failed: boolean;
  readonly onConnect: () => void;
}

function DirectedConnectButton({
  account,
  isConnected,
  isConnecting,
  failed,
  onConnect,
}: DirectedButtonProps) {
  const { t } = useTranslation();
  const reconnect = isConnected || Boolean(account) || failed;
  return (
    <Button
      type="button"
      variant={isConnected && !failed ? "quiet" : "default"}
      disabled={isConnecting}
      onClick={onConnect}
    >
      {isConnecting
        ? t(($) => {
            return reconnect
              ? $.connectors.directed.reconnecting
              : $.connectors.actions.connecting;
          })
        : t(($) => {
            return account?.scopeMismatch
              ? $.connectors.card.reviewPermissions
              : reconnect
                ? $.connectors.actions.reconnect
                : $.connectors.actions.connect;
          })}
    </Button>
  );
}

function DirectedConnectCardContent({
  account,
  icon,
  connectorLabel,
  connectorDescription,
  isConnected,
  isConnecting,
  canConnect,
  onConnect,
  attempt,
}: Omit<DirectedButtonProps, "failed"> & {
  readonly attempt: ConnectAttempt;
  readonly icon: ReactNode;
  readonly connectorLabel: string;
  readonly connectorDescription: string;
  readonly canConnect: boolean;
}) {
  const { t } = useTranslation();
  const action = useGet(directedParams$);
  const accountLabel = useConnectorAccountLabel();
  const title =
    account && !isConnected
      ? connectorLabel
      : t(
          ($) => {
            return isConnected && isConnecting
              ? $.connectors.callback.connecting
              : isConnected
                ? $.connectors.directed.connected
                : $.connectors.directed.connectDocumentTitle;
          },
          { connector: connectorLabel },
        );
  const description = account ? accountLabel(account) : connectorDescription;
  const failure = useAttemptFailure(attempt);
  const failed = failure !== null;
  const connect = canConnect && (
    <DirectedConnectButton
      account={account}
      isConnected={isConnected}
      isConnecting={isConnecting}
      failed={failed}
      onConnect={onConnect}
    />
  );
  const success = isConnected && !failed;
  const unavailable = !canConnect && !isConnected;
  const error = failed || unavailable;
  return (
    <ConnectorFlowCard
      iconContent={icon}
      status={
        error
          ? "error"
          : isConnecting
            ? "loading"
            : success
              ? "success"
              : "idle"
      }
      title={
        error
          ? t(
              ($) => {
                return $.connectors.callback.failedTitle;
              },
              { connector: connectorLabel },
            )
          : title
      }
      description={
        failed
          ? failure
          : unavailable
            ? t(($) => {
                return $.connectors.connectDialog.unavailable.title;
              })
            : description
      }
    >
      {account && !isConnected && <AccountStatus account={account} />}
      <ConnectorFlowActions
        threadId={action?.threadId ?? null}
        primary={!success && connect}
        secondary={success && connect}
      />
    </ConnectorFlowCard>
  );
}

function DirectedConnectCard() {
  const connectorSlug = useGet(directedConnectSlug$);
  const pollingDeviceAuthSlug = useGet(builtinPollingOAuthDeviceAuthSlug$);
  const [connectLoadable, connect] = useLoadableSet(connectDirectedConnector$);
  const signal = useGet(pageSignal$);
  const connector = useLoadable(directedConnector$);
  const connectModalKey = useGet(directedConnectModalKey$);
  const setDirectedConnectModalKey = useSet(setDirectedConnectModalKey$);

  if (!connectorSlug) {
    return <DirectedConnectFallback />;
  }

  const isConnecting =
    pollingDeviceAuthSlug === connectorSlug ||
    connectLoadable.state === "loading";
  if (connector.state === "loading") {
    return <DirectedConnectFallback loading />;
  }
  if (connector.state === "hasError" || !connector.data) {
    return <DirectedConnectFallback />;
  }
  const { item, accountOptions } = connector.data;
  const isConnected = item.connected;
  const canConnect = item.authMethods.length > 0;
  const connectModalOpen =
    connectModalKey?.connectorSlug === connectorSlug &&
    connectModalKey.signal === signal &&
    connectModalKey.connectionId === item.connection?.id;

  return (
    <>
      <DirectedConnectCardContent
        account={item.connection}
        icon={
          <ConnectorIcon
            icon={item.icon}
            size={CONNECTOR_ICON_SIZE}
            loading="eager"
          />
        }
        connectorLabel={item.label}
        connectorDescription={item.description ?? ""}
        isConnected={isConnected}
        isConnecting={isConnecting}
        canConnect={canConnect}
        onConnect={() => {
          detach(connect(item, accountOptions, signal), Reason.DomCallback);
        }}
        attempt={connectLoadable}
      />
      {connectModalOpen ? (
        <ConnectModal
          item={item}
          accountOptions={accountOptions}
          onClose={() => {
            setDirectedConnectModalKey(null, signal);
          }}
          origin={{ kind: "directed-connect" }}
        />
      ) : null}
    </>
  );
}

function DirectedConnectFallback({
  loading = false,
}: {
  readonly loading?: boolean;
}) {
  const { t } = useTranslation();
  const action = useGet(directedParams$);
  const connectorSlug = useGet(directedConnectSlug$);
  return (
    <ConnectorFlowCard
      status={loading ? "loading" : "error"}
      connectorSlug={connectorSlug}
      title={t(($) => {
        return loading
          ? $.connectors.accounts.loading
          : $.connectors.accounts.setupUnavailable;
      })}
      description={
        !loading &&
        t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })
      }
    >
      <ConnectorFlowActions
        threadId={action?.threadId ?? null}
        primary={
          !loading && (
            <Link
              target="_blank"
              rel="noopener noreferrer"
              pathname="/connectors"
              className={buttonVariants()}
            >
              {t(($) => {
                return $.connectors.accounts.manage;
              })}
            </Link>
          )
        }
      />
    </ConnectorFlowCard>
  );
}

function CustomDirectedConnectCard({
  connectorSlug,
}: {
  readonly connectorSlug: CustomConnectorSlug;
}) {
  const status = useLoadable(directedCustomConnector$);
  const dialogKey = useGet(directedConnectCustomDialogKey$);
  const setDialogKey = useSet(setDirectedConnectCustomDialogKey$);
  const [authorization, connectAuthorization] = useLoadableSet(
    connectCustomConnectorAuthorizationAndContinue$,
  );
  const signal = useGet(pageSignal$);
  const selection = status.state === "hasData" ? status.data : null;
  const connector = selection?.connector;
  const account = selection?.account;
  const accountOptions = defaultCustomConnectorAccountOptions(
    connector,
    account,
  );
  const dialogOpen =
    dialogKey?.connectorSlug === connectorSlug &&
    dialogKey.signal === signal &&
    dialogKey.connectionId === account?.id;

  if (status.state === "loading") {
    return <DirectedConnectFallback loading />;
  }
  if (!connector) {
    return <DirectedConnectFallback />;
  }

  const isConnected = selection?.connected === true;
  return (
    <>
      <DirectedConnectCardContent
        icon={
          <CustomConnectorIcon
            id={connector.id}
            iconDataUrl={connector.iconDataUrl}
            displayName={connector.displayName}
            size={CONNECTOR_ICON_SIZE}
          />
        }
        account={account}
        connectorLabel={connector.displayName}
        connectorDescription={customConnectorTarget(connector)}
        isConnected={isConnected}
        isConnecting={authorization.state === "loading"}
        canConnect={accountOptions !== null}
        onConnect={() => {
          if (!accountOptions) {
            return;
          }
          if (canConnectCustomDirectly(connector)) {
            detach(
              connectAuthorization(
                {
                  connector,
                  account: accountOptions.account,
                  displayAccount: account ?? undefined,
                  origin: { kind: "directed-connect" },
                },
                signal,
              ),
              Reason.DomCallback,
            );
            return;
          }
          setDialogKey({ connectorSlug, connectionId: account?.id }, signal);
        }}
        attempt={authorization}
      />
      {accountOptions && dialogOpen ? (
        <CustomConnectorConnectDialog
          connector={connector}
          accountMode={
            account
              ? { kind: "reconnect", connectionId: account.id, account }
              : { kind: "add" }
          }
          accountOptions={accountOptions}
          origin={{ kind: "directed-connect" }}
        />
      ) : null}
    </>
  );
}

function CustomDirectedReconnectCard({
  signals,
}: {
  readonly signals: CustomReconnectConnectorSignals;
}) {
  const loadable = useLastLoadable(signals.status$);
  const status =
    loadable.state === "hasData" && loadable.data.kind === "ready"
      ? loadable.data
      : null;
  const [pending, activate] = useLoadableSet(signals.activate$);
  const active = useGet(directedCustomReconnectDialog$);
  const signal = useGet(pageSignal$);
  if (!status) {
    return <DirectedConnectFallback loading={loadable.state === "loading"} />;
  }
  const isConnected = status.account.connectionStatus === "connected";
  return (
    <>
      <DirectedConnectCardContent
        icon={
          <CustomConnectorIcon
            id={status.connector.id}
            iconDataUrl={status.connector.iconDataUrl}
            displayName={status.connector.displayName}
            size={CONNECTOR_ICON_SIZE}
          />
        }
        connectorLabel={status.connector.displayName}
        connectorDescription={customConnectorTarget(status.connector)}
        account={status.account}
        isConnected={isConnected}
        isConnecting={pending.state === "loading"}
        canConnect
        onConnect={() => {
          detach(activate(signal), Reason.DomCallback);
        }}
        attempt={pending}
      />
      {active?.kind === "custom-reconnect" &&
        active.originalUrl === signals.originalUrl && (
          <CustomReconnectDialog action={active} />
        )}
    </>
  );
}

export function DirectedConnectPage() {
  const customConnectorSlug = useGet(directedConnectCustomSlug$);
  const accountTarget = useGet(directedConnectAccountTarget$);
  const customReconnect = useGet(directedCustomReconnect$);
  if (customReconnect) {
    return (
      <CustomDirectedReconnectCard
        key={customReconnect.originalUrl}
        signals={customReconnect}
      />
    );
  }
  if (customConnectorSlug && accountTarget.kind !== "default") {
    return <DirectedConnectFallback />;
  }
  return customConnectorSlug ? (
    <CustomDirectedConnectCard connectorSlug={customConnectorSlug} />
  ) : (
    <DirectedConnectCard />
  );
}
