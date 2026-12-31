import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import type { ReactNode } from "react";
import type { LoadableState } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Loader2, Plus } from "lucide-react";
import type { PlatformConnectorCatalogStatusItem } from "../../../../signals/connector-domain.ts";
import { cn } from "@okouai/ui";
import {
  ConnectorCardAction,
  ConnectorEntryCard,
} from "./connector-entry-card.tsx";
import { ConnectorIcon } from "./connector-icons.tsx";
import {
  launchConnectorConnect,
  type ConnectorConnectHandlers,
} from "./launch-connector-connect.ts";
import { MercuryDisclosure } from "./mercury-disclosure.tsx";

export type ConnectorInventoryStatus = "loading" | "unavailable" | "ready";

export function connectorInventoryStatus(
  state: LoadableState,
): ConnectorInventoryStatus {
  if (state === "hasData") {
    return "ready";
  }
  if (state === "hasError") {
    return "unavailable";
  }
  return "loading";
}

type ConnectorCardProps = {
  readonly connector: PlatformConnectorCatalogStatusItem;
  readonly hasAccounts: boolean;
  readonly inventoryStatus: ConnectorInventoryStatus;
  readonly busy: boolean;
  readonly connect: ConnectorConnectHandlers;
  readonly manageAccess?: ReactNode;
  readonly onManage: () => void;
};

export function ConnectorMembershipText({
  connected,
  status,
}: {
  readonly connected: boolean;
  readonly status: ConnectorInventoryStatus;
}) {
  const { t } = useTranslation();
  return (
    <span className="min-w-0 flex-1 text-xs text-muted-foreground">
      {status === "loading" ? (
        <LoadingSkeleton
          variant="text"
          label={t(($) => {
            return $.connectors.catalog.directory.loading;
          })}
        />
      ) : status === "unavailable" ? (
        t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })
      ) : connected ? (
        t(($) => {
          return $.connectors.accounts.manage;
        })
      ) : (
        t(($) => {
          return $.connectors.accounts.noAccounts;
        })
      )}
    </span>
  );
}

export function ConnectorCard({
  connector,
  hasAccounts,
  inventoryStatus,
  busy,
  connect,
  manageAccess,
  onManage,
}: ConnectorCardProps) {
  const { t } = useTranslation();
  const ready = inventoryStatus === "ready";
  const canActivate = !busy && ready;
  const activate = () => {
    if (!canActivate) {
      return;
    }
    if (hasAccounts) {
      onManage();
      return;
    }
    launchConnectorConnect({ connector, ...connect });
  };
  const actionLabel = hasAccounts
    ? t(
        ($) => {
          return $.connectors.accounts.managerTitle;
        },
        { connector: connector.label },
      )
    : t(
        ($) => {
          return $.connectors.card.connectAria;
        },
        { connector: connector.label },
      );
  return (
    <ConnectorEntryCard
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      label={connector.label}
      description={connector.description}
      showDescription={ready && !hasAccounts}
      interactive={canActivate}
      action={
        ready ? (
          <ConnectorCardAction
            aria-label={actionLabel}
            disabled={busy}
            onClick={activate}
          />
        ) : null
      }
      indicator={
        busy || (ready && !hasAccounts) ? (
          <span
            className={cn(
              "flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-muted-foreground",
              !busy && "border border-border/60",
            )}
            role={busy ? "status" : undefined}
            aria-label={
              busy
                ? t(($) => {
                    return $.connectors.actions.connecting;
                  })
                : undefined
            }
            aria-hidden={busy ? undefined : true}
          >
            {busy ? (
              <Loader2 size={16} className="animate-spin" />
            ) : (
              <Plus size={14} />
            )}
          </span>
        ) : null
      }
      status={
        <ConnectorMembershipText
          connected={hasAccounts}
          status={inventoryStatus}
        />
      }
      trailingAction={
        <div className="relative z-20 min-w-0 max-w-full">{manageAccess}</div>
      }
      footer={connector.slug === "mercury" ? <MercuryDisclosure /> : undefined}
    />
  );
}
