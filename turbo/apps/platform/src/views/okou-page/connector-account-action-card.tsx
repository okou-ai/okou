import { useLoadableSet } from "ccstate-react/experimental";
import {
  connectorAccountEffectiveLabel,
  connectorAccountExternalIdentity,
} from "@okouai/api-contracts/validators/connector-accounts";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { Button, cn } from "@okouai/ui";
import { PermissionGrantDurationSelect } from "../components/permission-grant-duration-select.tsx";
import { useSet, useGet, useLastLoadable, useLoadable } from "ccstate-react";
import { AlertCircle, Check, Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { CardReceipt } from "../../signals/chat-page/action-callback.ts";
import type {
  ConnectorAccountActionSignals,
  ConnectorAccountActionStatus,
} from "../../signals/chat-page/connector-account-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useCardReceiptLabel } from "./use-card-receipt.ts";
import { ChatCard } from "./components/chat-card.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";

export function ConnectorAccountActionCard({
  signals,
}: {
  readonly signals: ConnectorAccountActionSignals;
}) {
  // Keep the frame mounted while async states replace their content. WebKit can
  // clamp the chat's scroll position if the card collapses during a DOM commit.
  // Member approvals reserve space for wrapped consent copy and an error notice.
  return (
    <ChatCard className="h-[184px] w-full @[640px]:h-[124px]">
      <ConnectorAccountActionCardContent signals={signals} />
    </ChatCard>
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
    <div
      data-testid="connector-account-action-card-error"
      className="flex h-full w-full items-center gap-3 px-4 py-3"
    >
      <AlertCircle className="h-5 w-5 shrink-0 text-destructive" />
      <div className="min-w-0 flex-1 line-clamp-3 text-sm leading-5 text-muted-foreground">
        {t(($) => {
          return $.chat.connectorAccountApproval.loadFailed;
        })}
      </div>
    </div>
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
    <div
      data-testid="connector-account-action-card-unavailable"
      className="flex h-full w-full items-center gap-3 px-4 py-3"
    >
      <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground">
        <AlertCircle size={22} />
      </div>
      <div className="min-w-0">
        <div className="truncate text-[0.9375rem] font-medium leading-5 text-foreground">
          {t(($) => {
            return $.chat.connectorAccountApproval.unavailableTitle;
          })}
        </div>
        <div className="mt-0.5 line-clamp-2 text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.chat.connectorAccountApproval.unavailableDescription;
          })}
        </div>
      </div>
    </div>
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

function ConnectorAccountActionNotice({
  reconnectRequired,
  failed,
}: {
  readonly reconnectRequired: boolean;
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  const accountStatus = [
    failed
      ? t(($) => {
          return $.chat.connectorAccountApproval.actionFailed;
        })
      : null,
    reconnectRequired
      ? t(($) => {
          return $.chat.connectorAccountApproval.reconnectRequired;
        })
      : null,
  ]
    .filter(Boolean)
    .join(" ");
  return accountStatus ? (
    <div
      className={cn(
        "mt-1 truncate text-xs leading-4",
        failed ? "text-destructive" : "text-muted-foreground",
      )}
    >
      {accountStatus}
    </div>
  ) : null;
}

function MemberApprovalTitle({
  followup,
  account,
  allowed,
}: {
  readonly followup: CardReceipt | null;
  readonly account: string;
  readonly allowed: boolean;
}) {
  const { t } = useTranslation();
  const receipt = useCardReceiptLabel(followup);
  if (followup === "sent") {
    return t(($) => {
      return $.chat.connectorAccountApproval.continuationSent;
    });
  }
  return (
    receipt ??
    (allowed
      ? t(
          ($) => {
            return $.chat.connectorAccountApproval.allowed;
          },
          { account },
        )
      : t(
          ($) => {
            return $.chat.connectorAccountApproval.title;
          },
          { account },
        ))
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
  const select = useSet(signals.duration$);
  const pageSignal = useGet(pageSignal$);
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
  const target = accountTargetLabel(status.account, customConnectorLabel);
  const connector =
    connectorLoadable.state === "hasData" ? connectorLoadable.data : null;
  const connectorIcon =
    connector?.kind === "custom" ? (
      <CustomConnectorIcon
        id={connector.id}
        iconDataUrl={connector.iconDataUrl}
        displayName={connector.displayName ?? customConnectorLabel}
        size={22}
      />
    ) : (
      <ConnectorIcon
        icon={connector?.kind === "builtin" ? connector.icon : undefined}
        size={22}
      />
    );

  return (
    <div
      data-testid="connector-account-action-card"
      className="flex h-full w-full flex-col justify-between gap-3 px-4 py-3 text-left @[640px]:flex-row @[640px]:items-center"
    >
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground">
          {connectorIcon}
        </div>
        <div className="min-w-0 flex-1">
          <div className="flex items-center gap-1.5 text-[0.9375rem] font-medium leading-5 text-foreground">
            {followup === "sent" || (allowed && !followup) ? (
              <Check
                size={15}
                className="shrink-0 text-emerald-600 dark:text-emerald-400"
              />
            ) : null}
            <span className="truncate">
              <MemberApprovalTitle
                followup={followup}
                account={accountLabel}
                allowed={allowed}
              />
            </span>
          </div>
          <div className="mt-0.5 truncate text-sm leading-5 text-muted-foreground">
            {[target, identity && identity !== accountLabel ? identity : null]
              .filter(Boolean)
              .join(" · ")}
          </div>
          {!allowed && !followup && (
            <p className="mt-1 text-xs leading-4 text-muted-foreground">
              {t(($) => {
                return $.chat.connectorAccountApproval.memberScope;
              })}
            </p>
          )}
          <ConnectorAccountActionNotice
            reconnectRequired={
              status.account.connectionStatus === "reconnect-required"
            }
            failed={failed}
          />
        </div>
      </div>
      {followup ? null : (
        <div className="flex items-center justify-end gap-2">
          {!allowed && (
            <PermissionGrantDurationSelect
              value={duration}
              onValueChange={select}
              disabled={submitting}
              ariaLabel={t(($) => {
                return $.authorization.permission.durationLabel;
              })}
            />
          )}
          <Button
            size="sm"
            className="shrink-0"
            disabled={submitting}
            onClick={() => {
              detach(confirm(!allowed, pageSignal), Reason.DomCallback);
            }}
          >
            {submitting ? (
              <Loader2 className="mr-2 h-4 w-4 animate-spin" />
            ) : null}
            {submitting
              ? t(($) => {
                  return $.chat.connectorAccountApproval.continuing;
                })
              : allowed
                ? t(($) => {
                    return $.chat.connectorAccountApproval.continue;
                  })
                : t(($) => {
                    return duration === "1h"
                      ? $.chat.connectorAccountApproval.allowForHour
                      : $.authorization.permission.confirm;
                  })}
          </Button>
        </div>
      )}
    </div>
  );
}
