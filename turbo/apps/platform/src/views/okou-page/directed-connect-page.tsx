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
import { Check, Loader2 } from "lucide-react";
import { ConnectActionGroup, PageShell } from "./connect-page-shell.tsx";
import {
  ConnectorReturnLink,
  DirectedActionError,
  ProductBrandMarkLink,
} from "./directed-shared.tsx";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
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

function DirectedReturnLink({ secondary }: { readonly secondary: boolean }) {
  const action = useGet(directedParams$);
  return (
    <ConnectorReturnLink
      threadId={action?.threadId ?? null}
      secondary={secondary}
    />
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
  children,
}: {
  readonly account?: ConnectorAccountConnection | null;
  readonly icon: ReactNode;
  readonly connectorLabel: string;
  readonly connectorDescription: string;
  readonly isConnected: boolean;
  readonly isConnecting: boolean;
  readonly canConnect: boolean;
  readonly onConnect: () => void;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const accountLabel = useConnectorAccountLabel();
  const title =
    account && !isConnected
      ? connectorLabel
      : t(
          ($) => {
            return isConnected
              ? $.connectors.directed.connected
              : $.connectors.directed.connectDocumentTitle;
          },
          { connector: connectorLabel },
        );
  const description = account ? accountLabel(account) : connectorDescription;
  const reconnect = isConnected || Boolean(account);
  const connect = (
    <Button
      type="button"
      variant={isConnected ? "quiet" : "default"}
      disabled={isConnecting || !canConnect}
      onClick={onConnect}
    >
      {isConnecting && <Loader2 className="animate-spin" aria-hidden />}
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
  const back = <DirectedReturnLink secondary={!isConnected} />;
  return (
    <>
      <div
        className="flex w-full flex-col items-center gap-4 text-center wrap-anywhere"
        aria-live="polite"
      >
        <div className="relative flex size-16 items-center justify-center rounded-2xl bg-gray-50">
          {icon}
          {isConnected && (
            <span className="absolute -right-1 -bottom-1 flex size-6 items-center justify-center rounded-full border-2 border-card bg-emerald-600 text-on-filled">
              <Check size={14} aria-hidden />
            </span>
          )}
        </div>
        <div className="w-full space-y-2">
          <h1 className="text-xl font-semibold tracking-tight text-balance text-foreground">
            {title}
          </h1>
          {description && (
            <p className="text-sm leading-relaxed text-balance text-muted-foreground">
              {description}
            </p>
          )}
        </div>
        {account && !isConnected && <AccountStatus account={account} />}
      </div>
      {children}
      <ConnectActionGroup
        primary={isConnected ? back : connect}
        secondary={isConnected ? connect : back}
      />
    </>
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
    return null;
  }

  const isConnecting =
    pollingDeviceAuthSlug === connectorSlug ||
    connectLoadable.state === "loading";
  if (connector.state === "loading") {
    return <DirectedConnectFallback loading />;
  }
  if (connector.state === "hasError" || !connector.data) {
    return <DirectedConnectFallback connectorSlug={connectorSlug} />;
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
        icon={<ConnectorIcon icon={item.icon} size={40} loading="eager" />}
        connectorLabel={item.label}
        connectorDescription={item.description ?? ""}
        isConnected={isConnected}
        isConnecting={isConnecting}
        canConnect={canConnect}
        onConnect={() => {
          detach(connect(item, accountOptions, signal), Reason.DomCallback);
        }}
      >
        <DirectedActionError loadable={connectLoadable} />
      </DirectedConnectCardContent>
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
  connectorSlug,
}: {
  readonly loading?: boolean;
  readonly connectorSlug?: string;
}) {
  const { t } = useTranslation();
  return (
    <>
      {loading ? (
        <Loader2 size={24} className="animate-spin" />
      ) : (
        <>
          {connectorSlug && (
            <h1 className="text-xl font-semibold text-center wrap-anywhere">
              {connectorSlug}
            </h1>
          )}
          <LoadErrorRow
            message={t(($) => {
              return $.connectors.accounts.accountsUnavailable;
            })}
          />
          <Link
            pathname="/connectors"
            className="text-sm text-link hover:text-link-hover hover:underline"
          >
            {t(($) => {
              return $.connectors.accounts.manage;
            })}
          </Link>
        </>
      )}
      <DirectedReturnLink secondary />
    </>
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
    return <DirectedConnectFallback connectorSlug={connectorSlug} />;
  }

  return (
    <>
      <DirectedConnectCardContent
        icon={
          <CustomConnectorIcon
            id={connector.id}
            iconDataUrl={connector.iconDataUrl}
            displayName={connector.displayName}
            size={40}
          />
        }
        account={account}
        connectorLabel={connector.displayName}
        connectorDescription={customConnectorTarget(connector)}
        isConnected={selection?.connected === true}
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
      >
        <DirectedActionError loadable={authorization} />
      </DirectedConnectCardContent>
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
  const active = useGet(activeChatConnectorAction$);
  const signal = useGet(pageSignal$);
  if (!status) {
    return <DirectedConnectFallback loading={loadable.state === "loading"} />;
  }
  return (
    <>
      <DirectedConnectCardContent
        icon={
          <CustomConnectorIcon
            id={status.connector.id}
            iconDataUrl={status.connector.iconDataUrl}
            displayName={status.connector.displayName}
            size={40}
          />
        }
        connectorLabel={status.connector.displayName}
        connectorDescription={customConnectorTarget(status.connector)}
        account={status.account}
        isConnected={status.account.connectionStatus === "connected"}
        isConnecting={pending.state === "loading"}
        canConnect
        onConnect={() => {
          detach(activate(signal), Reason.DomCallback);
        }}
      >
        <DirectedActionError loadable={pending} />
      </DirectedConnectCardContent>
      {active?.kind === "custom-reconnect" &&
        active.originalUrl === signals.originalUrl && (
          <CustomReconnectDialog action={active} />
        )}
    </>
  );
}

function DirectedConnectBody() {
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
    return <DirectedConnectFallback connectorSlug={customConnectorSlug} />;
  }
  return customConnectorSlug ? (
    <CustomDirectedConnectCard connectorSlug={customConnectorSlug} />
  ) : (
    <DirectedConnectCard />
  );
}

export function DirectedConnectPage() {
  return (
    <PageShell brand={<ProductBrandMarkLink />}>
      <DirectedConnectBody />
    </PageShell>
  );
}
