import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import type { ReactNode } from "react";
import { Toolbar } from "@base-ui/react/toolbar";
import type { LoadableState } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronRight, Loader2, Plus } from "lucide-react";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { PlatformConnectorCatalogStatusItem } from "../../../../signals/connector-domain.ts";
import { Button, cn } from "@okouai/ui";
import { builtinConnectorCurrentConnectionStatus } from "../../../../signals/okou-page/settings/connectors.ts";
import {
  ConnectorCardAction,
  ConnectorEntryCard,
} from "./connector-entry-card.tsx";
import { ChatActionCard, ChatActionCardBody } from "../chat-action-card.tsx";
import { PermissionResult } from "../permission-card.tsx";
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

type AccountsConnectorCardProps = {
  readonly variant: "accounts";
  readonly panel?: { readonly summary: ReactNode; readonly menu: ReactNode };
  readonly connector: PlatformConnectorCatalogStatusItem;
  readonly hasAccounts: boolean;
  readonly inventoryStatus: ConnectorInventoryStatus;
  readonly busy: boolean;
  readonly connect: ConnectorConnectHandlers;
  readonly manageAccess?: ReactNode;
  readonly onManage: () => void;
};

type ActionConnectorCardProps = {
  readonly variant: "action";
  readonly icon: ReactNode;
  readonly label: string;
  readonly description?: ReactNode;
  readonly connected: boolean;
  readonly complete: boolean;
  readonly receipt?: string | null;
  readonly reconnectRequired: boolean;
  readonly reviewPermissions?: boolean;
  readonly error?: ReactNode;
  readonly busy: boolean;
  readonly onActivate: () => void;
};

type DirectoryConnectorCardProps = {
  readonly variant: "directory";
  readonly connector: PlatformConnectorCatalogStatusItem;
  readonly busy: boolean;
  readonly blocked: boolean;
  readonly connected: boolean;
  readonly unavailable?: boolean;
  readonly connect: ConnectorConnectHandlers;
  readonly onOpenDetail?: () => void;
};

type ConnectorCardProps =
  | DirectoryConnectorCardProps
  | AccountsConnectorCardProps
  | ActionConnectorCardProps;

/**
 * `okou-border` as utilities, plus the page-surface recipe inlined. The
 * directory renders through a dialog portal, so it keeps the neutral shadow
 * the way the other portalled surfaces already do; adopting `surfaceVariants`
 * here would newly pick up the gradient-theme elevation and change pixels.
 */
export const DIRECTORY_HAIRLINE = "border border-[hsl(var(--gray-400))]";
export const DIRECTORY_SURFACE = cn(
  "rounded-[1.25rem] bg-card transition-colors",
  DIRECTORY_HAIRLINE,
  "shadow-[0_2px_12px_hsl(30_6%_45%/0.05),0_0_0_0.5px_hsl(30_6%_45%/0.025)]",
);

/** Square container that gives every connector mark the same optical weight. */
export function ConnectorIconTile({
  icon,
  size = "md",
}: {
  readonly icon: PublicConnectorCatalogIcon | undefined;
  readonly size?: "md" | "lg";
}) {
  return (
    <span
      className={cn(
        "flex shrink-0 items-center justify-center overflow-hidden rounded-[10px] bg-gray-50",
        DIRECTORY_HAIRLINE,
        size === "lg" ? "h-13 w-13 rounded-[14px]" : "h-9 w-9",
      )}
    >
      <ConnectorIcon icon={icon} size={size === "lg" ? 32 : 22} />
    </span>
  );
}

function DirectoryConnectorCard({
  connector,
  busy,
  blocked,
  connected,
  unavailable = false,
  connect,
  onOpenDetail,
}: DirectoryConnectorCardProps) {
  const { t } = useTranslation();
  const interactive = !busy && !blocked && !unavailable;
  const status = builtinConnectorCurrentConnectionStatus(connector);
  const activate = () => {
    if (!interactive) {
      return;
    }
    if (
      connected ||
      (connector.connection !== null && connector.connection !== undefined)
    ) {
      onOpenDetail?.();
      return;
    }
    launchConnectorConnect({ connector, ...connect });
  };

  return (
    <Toolbar.Button
      type="button"
      disabled={!interactive}
      focusableWhenDisabled={false}
      aria-busy={busy || undefined}
      data-connector-slug={connector.slug}
      aria-label={
        connected
          ? t(
              ($) => {
                return $.chat.connectors.directory.openDetailAria;
              },
              { connector: connector.label },
            )
          : t(
              ($) => {
                return $.connectors.card.connectAria;
              },
              { connector: connector.label },
            )
      }
      className={cn(
        DIRECTORY_SURFACE,
        "flex flex-col overflow-hidden text-left focus:bg-state-selected",
        interactive && "hover:bg-card-hover",
        unavailable && "opacity-60",
      )}
      onClick={activate}
    >
      <span className="flex items-center gap-3 px-4 pb-2 pt-3.5">
        <ConnectorIconTile icon={connector.icon} />
        <span className="flex min-w-0 flex-1 items-center gap-1.5">
          <span
            data-testid="connector-card-label"
            className="min-w-0 truncate text-sm font-medium text-foreground"
          >
            {connector.label}
          </span>
        </span>
        <span
          className={cn(
            "flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-muted-foreground",
            !busy && !connected && !unavailable && "border border-border/60",
          )}
          aria-hidden="true"
        >
          {busy ? (
            <Loader2 size={16} className="animate-spin" />
          ) : connected ? (
            <ChevronRight size={16} />
          ) : (
            <Plus size={14} />
          )}
        </span>
      </span>
      {connected || unavailable ? (
        <span className="flex h-10 items-center gap-2 border-t border-border/50 px-4 text-xs">
          <span className="truncate text-muted-foreground">
            {unavailable
              ? t(($) => {
                  return $.chat.connectors.directory.askAdmin;
                })
              : status === "unavailable"
                ? t(($) => {
                    return $.connectors.accounts.setupUnavailable;
                  })
                : status === "scope-mismatch"
                  ? t(($) => {
                      return $.connectors.card.updatePermissions;
                    })
                  : status === "reconnect-required"
                    ? t(($) => {
                        return $.connectors.card.connectionExpired;
                      })
                    : t(($) => {
                        return $.connectors.card.connected;
                      })}
          </span>
        </span>
      ) : (
        <span className="px-4 pb-3.5">
          <span
            data-testid="connector-help-text"
            className="line-clamp-2 text-xs text-muted-foreground"
          >
            {connector.description}
          </span>
        </span>
      )}
    </Toolbar.Button>
  );
}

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

function ConnectorPanelContent({
  panel,
  connector,
  inventoryStatus,
  hasAccounts,
  busy,
  actionLabel,
  activate,
  manageAccess,
}: Pick<
  AccountsConnectorCardProps,
  "connector" | "inventoryStatus" | "hasAccounts" | "busy" | "manageAccess"
> & {
  readonly panel: NonNullable<AccountsConnectorCardProps["panel"]>;
  readonly actionLabel: string;
  readonly activate: () => void;
}) {
  const { t } = useTranslation();
  const ready = inventoryStatus === "ready";
  return (
    <>
      <div className="flex min-w-0 items-center gap-3">
        <ConnectorIconTile icon={connector.icon} size="lg" />
        <div className="min-w-0 flex-1">
          <h2 className="truncate text-xl font-semibold">{connector.label}</h2>
          {ready ? (
            <span className="text-sm text-muted-foreground">
              {hasAccounts
                ? panel.summary
                : t(($) => {
                    return $.appShell.sidebar.workspace.notConnected;
                  })}
            </span>
          ) : (
            <ConnectorMembershipText
              connected={false}
              status={inventoryStatus}
            />
          )}
        </div>
        {ready && hasAccounts && panel.menu}
      </div>
      <p className="text-sm leading-relaxed text-muted-foreground">
        {connector.description}
      </p>
      <div className="flex flex-wrap items-center gap-2">
        {ready && (
          <Button
            variant="outline"
            aria-label={actionLabel}
            disabled={busy}
            onClick={activate}
          >
            {busy && <Loader2 className="animate-spin" />}
            {hasAccounts
              ? t(($) => {
                  return $.connectors.accounts.manage;
                })
              : t(($) => {
                  return $.connectors.actions.connect;
                })}
          </Button>
        )}
        {manageAccess}
      </div>
      {connector.slug === "mercury" && <MercuryDisclosure />}
    </>
  );
}

function AccountsConnectorCard({
  connector,
  panel,
  hasAccounts,
  inventoryStatus,
  busy,
  connect,
  manageAccess,
  onManage,
}: AccountsConnectorCardProps) {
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
  if (panel) {
    return (
      <ConnectorPanelContent
        panel={panel}
        connector={connector}
        inventoryStatus={inventoryStatus}
        hasAccounts={hasAccounts}
        busy={busy}
        actionLabel={actionLabel}
        activate={activate}
        manageAccess={manageAccess}
      />
    );
  }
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

function ActionConnectorCard({
  icon,
  label,
  description,
  connected,
  complete,
  receipt,
  reconnectRequired,
  reviewPermissions,
  error,
  busy,
  onActivate,
}: ActionConnectorCardProps) {
  const { t } = useTranslation();
  const actionLabel = reviewPermissions
    ? t(($) => {
        return $.connectors.card.reviewPermissions;
      })
    : reconnectRequired
      ? t(($) => {
          return $.connectors.actions.reconnect;
        })
      : connected
        ? t(($) => {
            return $.chat.actions.continue;
          })
        : t(($) => {
            return $.connectors.actions.connect;
          });

  return (
    <ChatActionCard
      data-slot="connector-card"
      data-testid="connector-action-card"
    >
      <ChatActionCardBody
        icon={icon}
        title={<span data-testid="connector-card-label">{label}</span>}
        description={description}
        error={error}
      >
        {receipt ? (
          <span
            role="status"
            className="shrink-0 text-sm text-muted-foreground"
          >
            {receipt}
          </span>
        ) : complete ? (
          <PermissionResult allowed>
            {t(($) => {
              return $.connectors.card.connected;
            })}
          </PermissionResult>
        ) : (
          <Button
            type="button"
            disabled={busy}
            pending={busy}
            onClick={onActivate}
            className="shrink-0 px-3"
          >
            {actionLabel}
          </Button>
        )}
      </ChatActionCardBody>
    </ChatActionCard>
  );
}

export function ConnectorCard(props: ConnectorCardProps) {
  if (props.variant === "directory") {
    return <DirectoryConnectorCard {...props} />;
  }
  if (props.variant === "accounts") {
    return <AccountsConnectorCard {...props} />;
  }
  return <ActionConnectorCard {...props} />;
}
