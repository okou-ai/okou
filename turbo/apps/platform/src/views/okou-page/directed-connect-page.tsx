import { useGet, useSet, useLoadable, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, LoadErrorRow } from "@okouai/ui";
import type { CustomConnectorSlug } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { Link } from "../router/link.tsx";
import { AccountStatus } from "./components/settings/connector-account-manager-dialog.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { builtinPollingOAuthDeviceAuthSlug$ } from "../../signals/okou-page/settings/connectors.ts";
import { connectCustomConnectorAuthorizationAndContinue$ } from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  connectDirectedConnector$,
  continueConnectedConnector$,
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
import { pendingDirectedConnectorCallback$ } from "../../signals/connectors-page/directed-connector-callback.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { Check, Loader2 } from "lucide-react";
import { DirectedActionError, DirectedCardShell } from "./directed-shared.tsx";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { assistantName$ } from "../../signals/branding.ts";
import { canConnectCustomDirectly } from "../../signals/okou-page/settings/custom-connectors.ts";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import {
  activeChatConnectorAction$,
  type CustomReconnectConnectorSignals,
} from "../../signals/chat-page/connector-action-block.ts";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import {
  CustomConnectorConnectDialog,
  CustomReconnectDialog,
} from "./components/settings/custom-connector-connect-dialog.tsx";
import { customConnectorTarget } from "./components/settings/custom-connector-display.ts";
import { defaultCustomConnectorAccountOptions } from "../../signals/okou-page/settings/connector-account-dialogs.ts";

function ConnectActions({
  account,
  isConnected,
  isConnecting,
  disabled,
  onConnect,
}: {
  account?: ConnectorAccountConnection | null;
  isConnected: boolean;
  isConnecting: boolean;
  disabled: boolean;
  onConnect: () => void;
}) {
  const { t } = useTranslation();
  if (isConnected) {
    return (
      <>
        <div className="inline-flex h-9 w-[100px] items-center justify-center gap-1.5 text-sm font-medium text-emerald-600">
          <Check size={16} />
          {t(($) => {
            return $.connectors.card.connected;
          })}
        </div>
        <Button
          type="button"
          variant="link"
          size="xs"
          disabled={isConnecting || disabled}
          onClick={onConnect}
          className="h-auto gap-1.5 px-0 text-xs text-muted-foreground hover:text-foreground disabled:opacity-60"
        >
          {isConnecting && <Loader2 size={12} className="animate-spin" />}
          {isConnecting
            ? t(($) => {
                return $.connectors.directed.reconnecting;
              })
            : t(($) => {
                return $.connectors.actions.reconnect;
              })}
        </Button>
      </>
    );
  }
  return (
    <Button
      type="button"
      disabled={isConnecting || disabled}
      onClick={onConnect}
      className="min-w-[100px] disabled:opacity-60"
    >
      {isConnecting && <Loader2 size={14} className="animate-spin" />}
      {isConnecting
        ? t(($) => {
            return account
              ? $.connectors.directed.reconnecting
              : $.connectors.actions.connecting;
          })
        : t(($) => {
            return account?.scopeMismatch
              ? $.connectors.card.reviewPermissions
              : account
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
  assistantName,
  isLoading,
  isConnected,
  isConnecting,
  canConnect,
  onConnect,
  continuation,
}: {
  readonly account?: ConnectorAccountConnection | null;
  readonly icon: ReactNode;
  readonly connectorLabel: string;
  readonly connectorDescription: string;
  readonly assistantName: string;
  readonly isLoading: boolean;
  readonly isConnected: boolean;
  readonly isConnecting: boolean;
  readonly canConnect: boolean;
  readonly onConnect: () => void;
  readonly continuation?: ReactNode;
}) {
  const { t } = useTranslation();
  const accountLabel = useConnectorAccountLabel();
  return (
    <DirectedCardShell
      icon={icon}
      title={
        isConnected
          ? t(
              ($) => {
                return $.connectors.directed.connected;
              },
              { connector: connectorLabel },
            )
          : t(
              ($) => {
                return $.connectors.directed.needsConnector;
              },
              { assistantName, connector: connectorLabel },
            )
      }
      description={connectorDescription}
      isLoading={isLoading}
    >
      <div className="flex flex-col items-center justify-center gap-2">
        {account && (
          <p className="text-sm font-medium">{accountLabel(account)}</p>
        )}
        {account && !isConnected && <AccountStatus account={account} />}
        {continuation}
        <ConnectActions
          account={account}
          isConnected={isConnected}
          isConnecting={isConnecting}
          disabled={!canConnect}
          onConnect={onConnect}
        />
      </div>
    </DirectedCardShell>
  );
}

function DirectedConnectContinuation({
  connected,
  busy,
  onContinue,
}: {
  readonly connected: boolean;
  readonly busy: boolean;
  readonly onContinue: () => void;
}) {
  const { t } = useTranslation();
  const pending = useGet(pendingDirectedConnectorCallback$);
  const target = useGet(directedConnectAccountTarget$);
  if (!connected || !pending || target.kind !== "default") {
    return null;
  }
  return (
    <Button type="button" disabled={busy} onClick={onContinue}>
      {t(($) => {
        return $.chat.actions.continue;
      })}
    </Button>
  );
}

function DirectedConnectCard() {
  const connectorSlug = useGet(directedConnectSlug$);
  const assistantName = useGet(assistantName$);
  const pollingDeviceAuthSlug = useGet(builtinPollingOAuthDeviceAuthSlug$);
  const [connectLoadable, connect] = useLoadableSet(connectDirectedConnector$);
  const [continueLoadable, continueChat] = useLoadableSet(
    continueConnectedConnector$,
  );
  const signal = useGet(pageSignal$);
  const connector = useLoadable(directedConnector$);
  const connectModalKey = useGet(directedConnectModalKey$);
  const setDirectedConnectModalKey = useSet(setDirectedConnectModalKey$);

  if (!connectorSlug) {
    return null;
  }

  const isConnecting =
    pollingDeviceAuthSlug === connectorSlug ||
    connectLoadable.state === "loading";
  if (connector.state === "loading") {
    return (
      <DirectedCardShell icon={null} title="" description="" isLoading>
        {null}
      </DirectedCardShell>
    );
  }
  if (connector.state === "hasError" || !connector.data) {
    return <DirectedConnectAccountsError connectorSlug={connectorSlug} />;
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
        icon={<ConnectorIcon icon={item.icon} size={20} />}
        connectorLabel={item.label}
        connectorDescription={item.description ?? ""}
        assistantName={assistantName}
        isLoading={false}
        isConnected={isConnected}
        isConnecting={isConnecting}
        canConnect={canConnect && continueLoadable.state !== "loading"}
        onConnect={() => {
          detach(connect(item, accountOptions, signal), Reason.DomCallback);
        }}
        continuation={
          <>
            <DirectedActionError loadable={connectLoadable} />
            <DirectedActionError loadable={continueLoadable} />
            <DirectedConnectContinuation
              connected={isConnected}
              busy={isConnecting || continueLoadable.state === "loading"}
              onContinue={() => {
                if (item.connection) {
                  detach(
                    continueChat(connectorSlug, item.connection.id, signal),
                    Reason.DomCallback,
                  );
                }
              }}
            />
          </>
        }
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

function DirectedConnectAccountsError({
  connectorSlug,
}: {
  readonly connectorSlug: string;
}) {
  const { t } = useTranslation();
  return (
    <DirectedCardShell
      icon={<ConnectorIcon icon={undefined} size={20} />}
      title={connectorSlug}
      description=""
      isLoading={false}
    >
      <LoadErrorRow
        message={t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })}
      />
      <Link pathname="/connectors" className="text-sm underline">
        {t(($) => {
          return $.connectors.accounts.manage;
        })}
      </Link>
    </DirectedCardShell>
  );
}

function CustomDirectedConnectCard({
  connectorSlug,
}: {
  readonly connectorSlug: CustomConnectorSlug;
}) {
  const assistantName = useGet(assistantName$);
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

  if (status.state !== "loading" && !connector) {
    return <DirectedConnectAccountsError connectorSlug={connectorSlug} />;
  }

  return (
    <>
      <DirectedConnectCardContent
        icon={
          connector ? (
            <CustomConnectorIcon
              id={connector.id}
              iconDataUrl={connector.iconDataUrl}
              displayName={connector.displayName}
              size={20}
            />
          ) : null
        }
        account={account}
        connectorLabel={connector?.displayName ?? connectorSlug}
        connectorDescription={connector ? customConnectorTarget(connector) : ""}
        assistantName={assistantName}
        isLoading={status.state === "loading"}
        isConnected={selection?.connected === true}
        isConnecting={authorization.state === "loading"}
        canConnect={accountOptions !== null}
        onConnect={() => {
          if (!connector || !accountOptions) {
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
      />
      <DirectedActionError loadable={authorization} />
      {connector && accountOptions && dialogOpen ? (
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
  const { t } = useTranslation();
  const loadable = useLastLoadable(signals.status$);
  const status =
    loadable.state === "hasData" && loadable.data.kind === "ready"
      ? loadable.data
      : null;
  const [pending, activate] = useLoadableSet(signals.activate$);
  const active = useGet(activeChatConnectorAction$);
  const signal = useGet(pageSignal$);
  const accountLabel = useConnectorAccountLabel();
  return (
    <DirectedCardShell
      icon={
        status && (
          <CustomConnectorIcon
            id={status.connector.id}
            iconDataUrl={status.connector.iconDataUrl}
            displayName={status.connector.displayName}
            size={20}
          />
        )
      }
      title={
        status?.connector.displayName ??
        t(($) => {
          return $.connectors.actions.reconnect;
        })
      }
      description={status ? accountLabel(status.account) : ""}
      isLoading={loadable.state === "loading"}
    >
      {status ? (
        <div className="flex flex-col items-center justify-center gap-2">
          {status.account.connectionStatus !== "connected" && (
            <AccountStatus account={status.account} />
          )}
          <ConnectActions
            account={status.account}
            isConnected={status.account.connectionStatus === "connected"}
            isConnecting={pending.state === "loading"}
            disabled={false}
            onConnect={() => {
              detach(activate(signal), Reason.DomCallback);
            }}
          />
        </div>
      ) : (
        loadable.state !== "loading" && (
          <LoadErrorRow
            message={t(($) => {
              return $.connectors.accounts.accountsUnavailable;
            })}
          />
        )
      )}
      <DirectedActionError loadable={pending} />
      {active?.kind === "custom-reconnect" &&
        active.originalUrl === signals.originalUrl && (
          <CustomReconnectDialog action={active} />
        )}
    </DirectedCardShell>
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
    return <DirectedConnectAccountsError connectorSlug={customConnectorSlug} />;
  }
  return customConnectorSlug ? (
    <CustomDirectedConnectCard connectorSlug={customConnectorSlug} />
  ) : (
    <DirectedConnectCard />
  );
}
