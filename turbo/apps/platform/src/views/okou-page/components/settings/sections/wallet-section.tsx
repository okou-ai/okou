import { LoadingSkeleton } from "../../../../components/loading-skeleton.tsx";
import type { WalletConnectionStatus } from "@okouai/api-contracts/contracts/wallet";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
  LoadErrorRow,
} from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { EllipsisVertical, Loader2, Wallet } from "lucide-react";
import { useTranslation } from "react-i18next";
import { settingsActionSignal$ } from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import {
  connectWallet$,
  disconnectWallet$,
  walletConnection$,
} from "../../../../../signals/okou-page/settings/wallet.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { ConnectedIndicator } from "../../connected-indicator.tsx";
import { ConnectorEntryStatus } from "../connector-entry-card.tsx";
import { SettingsGroup, SettingsRow } from "../settings-list.tsx";
import { WalletTransactions } from "../wallet-transactions.tsx";
import { WalletCards } from "../wallet-cards.tsx";

function WalletConnectionNotice({
  status,
  disabled,
  onReconnect,
}: {
  readonly status: WalletConnectionStatus | null;
  readonly disabled: boolean;
  readonly onReconnect: () => void;
}) {
  const { t } = useTranslation();
  if (
    status?.connectionStatus !== "scope-mismatch" &&
    status?.connectionStatus !== "reconnect-required"
  ) {
    return null;
  }
  return (
    <div className="flex flex-wrap items-center gap-2 text-[13px] text-muted-foreground">
      <ConnectorEntryStatus
        tone="warning"
        label={
          status.connectionStatus === "scope-mismatch"
            ? t(($) => {
                return $.connectors.card.updatePermissions;
              })
            : t(($) => {
                return $.connectors.accounts.reconnectRequired;
              })
        }
      />
      <span aria-hidden="true">·</span>
      <Button
        type="button"
        variant="link"
        className="h-auto p-0 text-[13px]"
        disabled={disabled}
        onClick={onReconnect}
      >
        {t(($) => {
          return $.connectors.actions.reconnect;
        })}
      </Button>
    </div>
  );
}

function walletActionState(
  status: WalletConnectionStatus,
  disconnectOnly: boolean,
) {
  return {
    hasConnection:
      status.connectionStatus !== "not-connected" || disconnectOnly,
    showConnected:
      status.connected &&
      status.connectionStatus === "connected" &&
      !disconnectOnly,
  };
}

function WalletActions({
  status,
  disabled,
  busy,
  disconnectOnly,
  onReconnect,
  onDisconnect,
}: {
  readonly status: WalletConnectionStatus;
  readonly disabled: boolean;
  readonly busy: boolean;
  readonly disconnectOnly: boolean;
  readonly onReconnect: () => void;
  readonly onDisconnect: () => void;
}) {
  const { t } = useTranslation();
  const { hasConnection, showConnected } = walletActionState(
    status,
    disconnectOnly,
  );
  return (
    <>
      {showConnected && <ConnectedIndicator />}
      {busy && (
        <Loader2
          size={16}
          className="animate-spin text-muted-foreground"
          aria-label={t(($) => {
            return $.settings.shared.loading;
          })}
        />
      )}
      {!hasConnection && (
        <Button
          size="sm"
          disabled={disabled}
          pending={busy}
          onClick={onReconnect}
        >
          {t(($) => {
            return $.settings.wallet.connect;
          })}
        </Button>
      )}
      {hasConnection && (
        <DropdownMenu>
          <DropdownMenuTrigger
            render={
              <IconButton
                showTooltip
                className="-mr-2 size-8 text-muted-foreground disabled:opacity-50"
                disabled={disabled}
                aria-label={t(($) => {
                  return $.settings.shared.moreOptions;
                })}
              />
            }
          >
            <EllipsisVertical size={16} />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            {!disconnectOnly && status.connectionStatus === "connected" && (
              <DropdownMenuItem disabled={disabled} onClick={onReconnect}>
                {t(($) => {
                  return $.connectors.actions.reconnect;
                })}
              </DropdownMenuItem>
            )}
            <DropdownMenuItem
              disabled={disabled}
              className="text-destructive focus:text-destructive"
              onClick={onDisconnect}
            >
              {t(($) => {
                return $.settings.wallet.disconnect;
              })}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </>
  );
}

function WalletProblem({
  loadFailed,
  actionFailed,
}: {
  readonly loadFailed: boolean;
  readonly actionFailed: boolean;
}) {
  const { t } = useTranslation();
  return loadFailed ? (
    <LoadErrorRow
      message={t(($) => {
        return $.settings.wallet.loadError;
      })}
    />
  ) : actionFailed ? (
    <p role="alert" className="text-[13px] text-destructive">
      {t(($) => {
        return $.settings.wallet.actionError;
      })}
    </p>
  ) : null;
}

export function WalletSection() {
  const { t } = useTranslation();
  const connection = useLastLoadable(walletConnection$);
  const [connecting, connect] = useLoadableSet(connectWallet$);
  const [disconnecting, disconnect] = useLoadableSet(disconnectWallet$);
  const signal = useGet(settingsActionSignal$);
  const busy =
    connecting.state === "loading" || disconnecting.state === "loading";
  const status = connection.state === "hasData" ? connection.data : null;
  const disconnectOnly = Boolean(
    status?.revocationPending || disconnecting.state === "hasError",
  );
  const actions = status && walletActionState(status, disconnectOnly);
  // A menu on its own fits beside the text on any frame.
  const menuOnly = actions?.hasConnection && !actions.showConnected;
  const disabled = busy || !signal || signal.aborted;
  const failed =
    connecting.state === "hasError" || disconnecting.state === "hasError";
  const handleReconnect = () => {
    if (signal) {
      detach(connect(signal), Reason.DomCallback);
    }
  };
  return (
    <div className="flex flex-col gap-8">
      <SettingsGroup
        label={t(($) => {
          return $.connectors.callback.linkLabel;
        })}
      >
        <SettingsRow
          setting="wallet-connection"
          below={!menuOnly}
          icon={Wallet}
          title={
            <h3>
              {t(($) => {
                return $.connectors.callback.linkLabel;
              })}
            </h3>
          }
          description={t(($) => {
            return $.settings.wallet.description;
          })}
          status={
            <>
              <WalletConnectionNotice
                status={status}
                disabled={disabled || disconnectOnly}
                onReconnect={handleReconnect}
              />
              <WalletProblem
                loadFailed={connection.state === "hasError"}
                actionFailed={failed}
              />
            </>
          }
        >
          {status ? (
            <WalletActions
              status={status}
              disabled={disabled}
              busy={busy}
              disconnectOnly={disconnectOnly}
              onReconnect={handleReconnect}
              onDisconnect={() => {
                if (signal) {
                  detach(disconnect(signal), Reason.DomCallback);
                }
              }}
            />
          ) : connection.state === "loading" ? (
            <LoadingSkeleton
              variant="text"
              label={t(($) => {
                return $.settings.shared.loading;
              })}
            />
          ) : null}
        </SettingsRow>
      </SettingsGroup>
      {status?.connected &&
        !status.revocationPending &&
        status.authorization?.capabilities.paymentMethods && <WalletCards />}
      <WalletTransactions />
    </div>
  );
}
