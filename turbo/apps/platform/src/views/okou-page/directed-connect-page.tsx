import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, LoadErrorRow } from "@okouai/ui";
import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type { CustomConnectorSlug } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import { withMemberAccount } from "../../signals/external/connectors.ts";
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
  directedConnectCustomConnected$,
  directedConnectAccountTarget$,
  directedConnectCatalogItem$,
  directedConnectExactAccount$,
  directedConnectAccounts$,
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
import { customConnectors$ } from "../../signals/okou-page/settings/custom-connectors.ts";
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
import {
  defaultBuiltinConnectorAccountOptions,
  defaultCustomConnectorAccountOptions,
  type ConnectorAccountMutationOptions,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";

function ConnectActions({
  isConnected,
  isConnecting,
  disabled,
  onConnect,
}: {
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
      className="w-[100px] px-0 disabled:opacity-60"
    >
      {isConnecting && <Loader2 size={14} className="animate-spin" />}
      {isConnecting
        ? t(($) => {
            return $.connectors.actions.connecting;
          })
        : t(($) => {
            return $.connectors.actions.connect;
          })}
    </Button>
  );
}

interface DirectedConnectCatalogState {
  readonly item: PlatformConnectorCatalogStatusItem | undefined;
  readonly isConnected: boolean;
  readonly isLoading: boolean;
  readonly unavailable: boolean;
}

function useDirectedConnectCatalogState(
  connectorSlug: ConnectorSlug | null,
): DirectedConnectCatalogState {
  const itemLoadable = useLastLoadable(directedConnectCatalogItem$);
  // The last entry is kept across a reload, never shown for another slug.
  const catalogLoaded =
    itemLoadable.state === "hasData" &&
    (itemLoadable.data === null || itemLoadable.data.slug === connectorSlug);
  const item =
    catalogLoaded && connectorSlug
      ? (itemLoadable.data ?? undefined)
      : undefined;
  const isConnected = item?.connected ?? false;
  return {
    item,
    isConnected,
    isLoading: connectorSlug !== null && !catalogLoaded,
    unavailable: connectorSlug !== null && catalogLoaded && !item,
  };
}

type DirectedConnectAccountState =
  | {
      readonly kind: "default";
      readonly account: ConnectorAccountConnection | null;
    }
  | { readonly kind: "loading" }
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "exact";
      readonly account: ConnectorAccountConnection;
    };

function useDirectedConnectAccountState(): DirectedConnectAccountState {
  const target = useGet(directedConnectAccountTarget$);
  const accountLoadable = useLastLoadable(directedConnectExactAccount$);
  const accountsLoadable = useLastLoadable(directedConnectAccounts$);
  if (target.kind === "default") {
    if (accountsLoadable.state === "loading") {
      return { kind: "loading" };
    }
    return accountsLoadable.state === "hasData" &&
      accountsLoadable.data.available
      ? {
          kind: "default",
          account: accountsLoadable.data.defaultConnection,
        }
      : { kind: "unavailable" };
  }
  if (target.kind === "invalid") {
    return { kind: "unavailable" };
  }
  if (accountLoadable.state === "loading") {
    return { kind: "loading" };
  }
  if (accountLoadable.state === "hasData" && accountLoadable.data) {
    return { kind: "exact", account: accountLoadable.data };
  }
  return { kind: "unavailable" };
}

interface DirectedConnectPresentation {
  readonly accountOptions: ConnectorAccountMutationOptions | null;
  readonly reconnectAuthMethod: ConnectorAuthMethodId | undefined;
  readonly isConnected: boolean;
  readonly isLoading: boolean;
  readonly unavailable: boolean;
}

function directedConnectPresentation(args: {
  readonly accountState: DirectedConnectAccountState;
  readonly catalogState: DirectedConnectCatalogState;
}): DirectedConnectPresentation {
  const { accountState, catalogState } = args;
  if (catalogState.unavailable || accountState.kind === "unavailable") {
    return {
      accountOptions: null,
      reconnectAuthMethod: undefined,
      isConnected: false,
      isLoading: false,
      unavailable: true,
    };
  }
  if (accountState.kind === "loading") {
    return {
      accountOptions: null,
      reconnectAuthMethod: undefined,
      isConnected: catalogState.isConnected,
      isLoading: true,
      unavailable: false,
    };
  }
  if (accountState.kind === "exact") {
    return {
      accountOptions: {
        account: {
          intent: "reconnect",
          connectionId: accountState.account.id,
        },
      },
      reconnectAuthMethod: accountState.account.authMethod,
      isConnected: true,
      isLoading: catalogState.isLoading,
      unavailable: false,
    };
  }
  const accountOptions = defaultBuiltinConnectorAccountOptions(
    catalogState.item,
  );
  return {
    accountOptions,
    reconnectAuthMethod:
      accountOptions?.account.intent === "reconnect"
        ? catalogState.item?.connection?.authMethod
        : undefined,
    isConnected: catalogState.isConnected,
    isLoading: catalogState.isLoading,
    unavailable: false,
  };
}

function useDirectedConnectPresentation(connectorSlug: ConnectorSlug | null): {
  readonly item: PlatformConnectorCatalogStatusItem | undefined;
  readonly presentation: DirectedConnectPresentation;
} {
  const accountState = useDirectedConnectAccountState();
  const catalogState = useDirectedConnectCatalogState(connectorSlug);
  const account =
    accountState.kind === "default" ? accountState.account : undefined;
  const item =
    catalogState.item && account !== undefined
      ? withMemberAccount(catalogState.item, account)
      : catalogState.item;
  const isConnected =
    account !== undefined
      ? (item?.connected ?? false)
      : catalogState.isConnected;
  return {
    item,
    presentation: directedConnectPresentation({
      accountState,
      catalogState: { ...catalogState, item, isConnected },
    }),
  };
}

function DirectedConnectCardContent({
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
        {continuation}
        <ConnectActions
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
  const { item, presentation } = useDirectedConnectPresentation(connectorSlug);
  const connectModalKey = useGet(directedConnectModalKey$);
  const setDirectedConnectModalKey = useSet(setDirectedConnectModalKey$);

  if (!connectorSlug) {
    return null;
  }

  const isConnecting =
    pollingDeviceAuthSlug === connectorSlug ||
    connectLoadable.state === "loading";
  if (presentation.unavailable) {
    return (
      <DirectedConnectAccountsError item={item} connectorSlug={connectorSlug} />
    );
  }
  const { accountOptions, reconnectAuthMethod, isConnected, isLoading } =
    presentation;
  const canConnect =
    (item?.authMethods.length ?? 0) > 0 && accountOptions !== null;
  const connectModalOpen =
    connectModalKey?.connectorSlug === connectorSlug &&
    connectModalKey.signal === signal;

  return (
    <>
      <DirectedConnectCardContent
        icon={<ConnectorIcon icon={item?.icon} size={20} />}
        connectorLabel={item?.label ?? connectorSlug}
        connectorDescription={item?.description ?? ""}
        assistantName={assistantName}
        isLoading={isLoading}
        isConnected={isConnected}
        isConnecting={isConnecting}
        canConnect={canConnect && continueLoadable.state !== "loading"}
        onConnect={() => {
          if (canConnect && item) {
            detach(connect(item, accountOptions, signal), Reason.DomCallback);
          }
        }}
        continuation={
          <DirectedConnectContinuation
            connected={isConnected}
            busy={isConnecting || continueLoadable.state === "loading"}
            onContinue={() => {
              detach(continueChat(connectorSlug, signal), Reason.DomCallback);
            }}
          />
        }
      />
      <DirectedActionError loadable={connectLoadable} />
      <DirectedActionError loadable={continueLoadable} />
      {connectModalOpen && item && accountOptions ? (
        <ConnectModal
          item={item}
          accountOptions={accountOptions}
          reconnectAuthMethod={reconnectAuthMethod}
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
  item,
  connectorSlug,
}: {
  readonly item: PlatformConnectorCatalogStatusItem | undefined;
  readonly connectorSlug: ConnectorSlug;
}) {
  const { t } = useTranslation();
  const accounts = useLastLoadable(directedConnectAccounts$);
  if (accounts.state !== "hasError") {
    return null;
  }
  return (
    <DirectedCardShell
      icon={<ConnectorIcon icon={item?.icon} size={20} />}
      title={item?.label ?? connectorSlug}
      description={item?.description ?? ""}
      isLoading={false}
    >
      <LoadErrorRow
        message={t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })}
      />
    </DirectedCardShell>
  );
}

function CustomDirectedConnectCard({
  connectorSlug,
}: {
  readonly connectorSlug: CustomConnectorSlug;
}) {
  const assistantName = useGet(assistantName$);
  const connectorsLoadable = useLastLoadable(customConnectors$);
  const connectedLoadable = useLastLoadable(directedConnectCustomConnected$);
  const dialogKey = useGet(directedConnectCustomDialogKey$);
  const setDialogKey = useSet(setDirectedConnectCustomDialogKey$);
  const [authorization, connectAuthorization] = useLoadableSet(
    connectCustomConnectorAuthorizationAndContinue$,
  );
  const signal = useGet(pageSignal$);
  const connector =
    connectorsLoadable.state === "hasData"
      ? connectorsLoadable.data.find((candidate) => {
          return candidate.slug === connectorSlug;
        })
      : undefined;
  const accountOptions = defaultCustomConnectorAccountOptions(connector);
  const dialogOpen =
    dialogKey?.connectorSlug === connectorSlug && dialogKey.signal === signal;

  if (connectorsLoadable.state === "hasData" && !connector) {
    return null;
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
        connectorLabel={connector?.displayName ?? connectorSlug}
        connectorDescription={connector ? customConnectorTarget(connector) : ""}
        assistantName={assistantName}
        isLoading={
          connectorsLoadable.state === "loading" ||
          connectedLoadable.state === "loading"
        }
        isConnected={
          connectedLoadable.state === "hasData" && connectedLoadable.data
        }
        isConnecting={authorization.state === "loading"}
        canConnect={
          connector !== undefined &&
          accountOptions !== null &&
          connectedLoadable.state === "hasData"
        }
        onConnect={() => {
          if (!connector || !accountOptions) {
            return;
          }
          if (
            connector.authMode === "oauth" ||
            connector.authMode === "automatic"
          ) {
            detach(
              connectAuthorization(
                {
                  connector,
                  account: accountOptions.account,
                  origin: { kind: "directed-connect" },
                },
                signal,
              ),
              Reason.DomCallback,
            );
            return;
          }
          setDialogKey({ connectorSlug }, signal);
        }}
      />
      <DirectedActionError loadable={connectedLoadable} />
      <DirectedActionError loadable={authorization} />
      {connector && accountOptions && dialogOpen ? (
        <CustomConnectorConnectDialog
          connector={connector}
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
          {status.account.connectionStatus === "connected" ? (
            <ConnectActions
              isConnected
              isConnecting={pending.state === "loading"}
              disabled={false}
              onConnect={() => {
                detach(activate(signal), Reason.DomCallback);
              }}
            />
          ) : (
            <Button
              type="button"
              disabled={pending.state === "loading"}
              onClick={() => {
                return detach(activate(signal), Reason.DomCallback);
              }}
            >
              {pending.state === "loading" && (
                <Loader2 size={14} className="animate-spin" />
              )}
              {pending.state === "loading"
                ? t(($) => {
                    return $.connectors.directed.reconnecting;
                  })
                : t(($) => {
                    return $.connectors.actions.reconnect;
                  })}
            </Button>
          )}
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
    return <CustomDirectedReconnectCard signals={customReconnect} />;
  }
  if (customConnectorSlug && accountTarget.kind !== "default") {
    return null;
  }
  return customConnectorSlug ? (
    <CustomDirectedConnectCard connectorSlug={customConnectorSlug} />
  ) : (
    <DirectedConnectCard />
  );
}
