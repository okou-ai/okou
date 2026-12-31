import { useGet, useSet, useLoadable, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, LoadErrorRow, cn } from "@okouai/ui";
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
import { Loader2, UserRound } from "lucide-react";
import { platformOkouMarkDarkImg } from "../../lib/static-assets.ts";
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

const CONNECTOR_ICON_SIZE = 38;

function ConnectionIcons({
  icon,
  isConnected,
  isConnecting,
}: {
  readonly icon: ReactNode;
  readonly isConnected: boolean;
  readonly isConnecting: boolean;
}) {
  const tile =
    "grid size-14.5 place-items-center rounded-[17px] border border-border bg-card shadow-surface";
  const colors = isConnected
    ? {
        outer: "fill-[#c5e4d9] dark:fill-[#376256]",
        middle: "fill-[#91d7bb] dark:fill-[#448b70]",
        inner: "fill-[#5cbe99] dark:fill-[#57ad89]",
        disc: "fill-[#daf7e9] dark:fill-[#143f34]",
      }
    : {
        outer: "fill-[#dedbd8] dark:fill-[#524f4d]",
        middle: "fill-[#c7c4c0] dark:fill-[#6c6966]",
        inner: "fill-[#aba9a6] dark:fill-[#93918c]",
        disc: "fill-[#f4f2f0] dark:fill-[#423f3b]",
      };
  const PendingIcon = isConnecting ? Loader2 : UserRound;
  return (
    <div className="flex h-17.5 items-center">
      <div className={tile}>
        <img
          src={platformOkouMarkDarkImg}
          alt=""
          width={36}
          height={36}
          className="dark:invert"
        />
      </div>
      <svg width="84" height="64" viewBox="-42 -32 84 64" aria-hidden>
        <g className={colors.outer}>
          <circle cx="-36" r="1.65" />
          <circle cx="36" r="1.65" />
        </g>
        <g className={colors.middle}>
          <circle cx="-28.5" r="1.65" />
          <circle cx="28.5" r="1.65" />
        </g>
        <g className={colors.inner}>
          <circle cx="-21" r="1.65" />
          <circle cx="21" r="1.65" />
        </g>
        <circle r="15" className={colors.disc} />
        {isConnected ? (
          <path
            className="fill-[#00855c] dark:fill-[#65e0ad]"
            transform="translate(0 -0.12) scale(0.97)"
            d="M-7.75 1.12C-8.37 .51 -8.37 -.46 -7.77 -1.09C-7.15 -1.73 -6.14 -1.74 -5.51 -1.13L-2.05 2.21L5.55 -5.29C6.14 -5.87 7.1 -5.87 7.7 -5.29C8.31 -4.69 8.33 -3.74 7.76 -3.11L-.78 5.54C-1.48 6.25 -2.58 6.25 -3.29 5.56Z"
          />
        ) : (
          <PendingIcon
            x={-8}
            y={-8}
            size={16}
            strokeWidth={2.25}
            className={cn(
              "text-[#64615f] dark:text-[#e2dfd9]",
              isConnecting && "motion-safe:animate-spin",
            )}
          />
        )}
      </svg>
      <div className={tile}>{icon}</div>
    </div>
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
      {isConnected && isConnecting && (
        <Loader2 className="motion-safe:animate-spin" aria-hidden />
      )}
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
        <ConnectionIcons
          icon={icon}
          isConnected={isConnected}
          isConnecting={isConnecting}
        />
        <div className="w-full space-y-2">
          <h1 className="text-[22px] leading-[1.28] font-semibold tracking-[-0.035em] text-balance text-foreground max-[390px]:text-xl [&:lang(zh)]:tracking-[-0.02em]">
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
