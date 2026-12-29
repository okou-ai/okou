import { useLoadableSet } from "ccstate-react/experimental";
import {
  connectorAccountEffectiveLabel,
  connectorAccountExternalIdentity,
} from "@okouai/api-contracts/validators/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { Button, buttonVariants } from "@okouai/ui";
import { Link } from "../router/link.tsx";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/validators/custom-connectors";
import { useBuiltinConnectorConnectHandlers } from "./connector-account-dialogs.tsx";
import { useCustomConnectorAccountConnect } from "./components/settings/custom-connectors-panel.tsx";
import { USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS } from "../../signals/permission-allow/permission-grant-expiration.ts";
import { AllowDurationButton } from "./components/allow-duration.tsx";
import { useGet, useSet, useLastLoadable, useLoadable } from "ccstate-react";
import { AlertCircle, Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { CardReceipt } from "../../signals/chat-page/action-callback.ts";
import type {
  ConnectorAccountActionConnector,
  ConnectorAccountActionSignals,
  ConnectorAccountActionStatus,
} from "../../signals/chat-page/connector-account-action-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { useCardReceiptLabel } from "./use-card-receipt.ts";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardFacts,
} from "./components/chat-action-card.tsx";
import { PermissionResult } from "./components/permission-card.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";

export function ConnectorAccountActionCard({
  signals,
}: {
  readonly signals: ConnectorAccountActionSignals;
}) {
  // Keep the frame mounted while async states replace their content. WebKit can
  // clamp the chat's scroll position if the card collapses during a DOM commit.
  return (
    <ChatActionCard>
      <ConnectorAccountActionCardContent signals={signals} />
    </ChatActionCard>
  );
}

function ConnectorAccountActionCardContent({
  signals,
}: {
  readonly signals: ConnectorAccountActionSignals;
}) {
  const loadable = useLoadable(signals.status$);
  const last = useLastLoadable(signals.status$);
  if (loadable.state === "loading" && last.state !== "hasData") {
    return <ConnectorAccountActionCardLoading />;
  }
  if (loadable.state === "hasError" && last.state !== "hasData") {
    return <ConnectorAccountActionCardError />;
  }
  const status =
    loadable.state === "hasData"
      ? loadable.data
      : last.state === "hasData"
        ? last.data
        : null;
  return status ? (
    <LoadedConnectorAccountActionCard signals={signals} status={status} />
  ) : null;
}

function ConnectorAccountActionCardLoading() {
  return (
    <div
      data-testid="connector-account-action-card-loading"
      className="flex h-full w-full items-center justify-center px-4 py-3"
    >
      <Loader2 className="h-5 w-5 animate-spin text-muted-foreground" />
    </div>
  );
}

function ConnectorAccountActionCardError() {
  const { t } = useTranslation();
  return (
    <ChatActionCardBody
      data-testid="connector-account-action-card-error"
      icon={<AlertCircle size={22} className="text-muted-foreground" />}
      title={t(($) => {
        return $.chat.connectorAccountApproval.accountFallback;
      })}
      error={t(($) => {
        return $.chat.connectorAccountApproval.loadFailed;
      })}
    />
  );
}

function LoadedConnectorAccountActionCard({
  signals,
  status,
}: {
  readonly signals: ConnectorAccountActionSignals;
  readonly status: ConnectorAccountActionStatus;
}) {
  if (status.kind === "unavailable") {
    return <UnavailableConnectorAccountActionCard />;
  }
  return <ReadyConnectorAccountActionCard signals={signals} status={status} />;
}

function UnavailableConnectorAccountActionCard() {
  const { t } = useTranslation();
  return (
    <ChatActionCardBody
      data-testid="connector-account-action-card-unavailable"
      icon={<AlertCircle size={22} className="text-muted-foreground" />}
      title={t(($) => {
        return $.chat.connectorAccountApproval.unavailableTitle;
      })}
      description={t(($) => {
        return $.chat.connectorAccountApproval.unavailableDescription;
      })}
    />
  );
}

function accountTargetLabel(
  account: ConnectorAccountConnection,
  customConnectorLabel: string,
): string {
  return account.target.kind === "builtin"
    ? account.target.connectorSlug
    : `${customConnectorLabel} · ${account.target.customConnectorId.slice(0, 8)}`;
}

function ConnectorAccountActionResult({
  followup,
}: {
  readonly followup: CardReceipt;
}) {
  const receipt = useCardReceiptLabel(followup);
  // Whether access still stands is the second line's to say: it can be revoked
  // after the answer went out.
  return followup === "sent" ? (
    <PermissionResult allowed>{receipt}</PermissionResult>
  ) : (
    <span role="status" className="text-sm text-muted-foreground">
      {receipt}
    </span>
  );
}

function ConnectorAccountIcon({
  connector,
  customLabel,
}: {
  readonly connector: ConnectorAccountActionConnector | null;
  readonly customLabel: string;
}) {
  return connector?.kind === "custom" ? (
    <CustomConnectorIcon
      id={connector.id}
      iconDataUrl={connector.definition?.iconDataUrl ?? null}
      displayName={connector.definition?.displayName ?? customLabel}
      size={22}
    />
  ) : (
    <ConnectorIcon icon={connector?.definition?.icon} size={22} />
  );
}

function AccountRepairButton({
  account,
  connector,
  loading,
}: {
  readonly account: ConnectorAccountConnection;
  readonly connector: ConnectorAccountActionConnector | null;
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  const builtin = useBuiltinConnectorConnectHandlers();
  const custom = useCustomConnectorAccountConnect();
  if (
    !loading &&
    (!connector?.definition ||
      (connector.kind === "custom" &&
        isIntegrationManagedCustomConnector(connector.definition)))
  ) {
    return (
      <Link
        pathname="/connectors"
        className={buttonVariants({ variant: "neutral" })}
      >
        {t(($) => {
          return $.connectors.accounts.manage;
        })}
      </Link>
    );
  }
  // A repair never carries the member approval or its callback.
  return (
    <Button
      disabled={loading || builtin.connecting || custom.connecting}
      onClick={() => {
        if (connector?.kind === "builtin" && connector.definition) {
          builtin.reconnect(connector.definition, account);
        } else if (connector?.kind === "custom" && connector.definition) {
          custom.launch(connector.definition, {
            kind: "reconnect",
            connectionId: account.id,
            account,
          });
        }
      }}
    >
      {t(($) => {
        return account.scopeMismatch
          ? $.connectors.card.reviewPermissions
          : $.connectors.actions.reconnect;
      })}
    </Button>
  );
}

function ReadyConnectorAccountActionCard({
  signals,
  status,
}: {
  readonly signals: ConnectorAccountActionSignals;
  readonly status: Extract<ConnectorAccountActionStatus, { kind: "ready" }>;
}) {
  const { t } = useTranslation();
  const duration = useGet(signals.duration$);
  const setDuration = useSet(signals.setDuration$);
  const viewSignal = useViewSignal();
  const [operation, confirm] = useLoadableSet(signals.confirm$);
  const connectorLoadable = useLastLoadable(signals.connector$);
  const allowed = status.allowed;
  const followup = useGet(signals.followup$);
  const submitting = operation.state === "loading";
  const failed = !followup && operation.state === "hasError";
  const accountLabel = connectorAccountEffectiveLabel(
    status.account,
    t(($) => {
      return $.chat.connectorAccountApproval.accountFallback;
    }),
  );
  const identity = connectorAccountExternalIdentity(status.account);
  const customConnectorLabel = t(($) => {
    return $.chat.connectorAccountApproval.customConnector;
  });
  const connector =
    connectorLoadable.state === "hasData" ? connectorLoadable.data : null;
  const target =
    (connector?.kind === "builtin" && connector.definition?.label) ||
    accountTargetLabel(status.account, customConnectorLabel);
  const reconnectRequired = status.account.scopeMismatch
    ? t(($) => {
        return $.connectors.card.updatePermissions;
      })
    : status.account.connectionStatus === "reconnect-required" &&
      t(($) => {
        return $.chat.connectorAccountApproval.reconnectRequired;
      });
  const scope =
    (allowed || !followup) &&
    t(($) => {
      return allowed
        ? $.chat.permissions.allowed
        : $.chat.connectorAccountApproval.memberScope;
    });
  const description = (
    <ChatActionCardFacts
      facts={[
        target,
        identity && identity !== accountLabel ? identity : null,
        scope,
      ]}
    />
  );

  return (
    <ChatActionCardBody
      data-testid="connector-account-action-card"
      icon={
        <ConnectorAccountIcon
          connector={connector}
          customLabel={customConnectorLabel}
        />
      }
      title={t(
        ($) => {
          return $.chat.permissions.connectorTitle;
        },
        { connectorName: accountLabel },
      )}
      description={reconnectRequired || description}
      details={
        <>
          <p className="font-medium">{description}</p>
          {reconnectRequired && (
            <p className="text-muted-foreground">{reconnectRequired}</p>
          )}
        </>
      }
      error={
        failed &&
        t(($) => {
          return $.chat.connectorAccountApproval.actionFailed;
        })
      }
    >
      {followup ? (
        <ConnectorAccountActionResult followup={followup} />
      ) : reconnectRequired ? (
        <AccountRepairButton
          account={status.account}
          connector={connector}
          loading={connectorLoadable.state === "loading"}
        />
      ) : allowed ? (
        <Button
          className="px-3"
          disabled={submitting}
          pending={submitting}
          onClick={() => {
            detach(confirm(false, duration, viewSignal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.chat.connectorAccountApproval.continue;
          })}
        </Button>
      ) : (
        <AllowDurationButton
          options={USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS}
          value={duration}
          select={setDuration}
          disabled={submitting}
          pending={submitting}
          allow={(choice) => {
            detach(confirm(true, choice, viewSignal), Reason.DomCallback);
          }}
        />
      )}
    </ChatActionCardBody>
  );
}
