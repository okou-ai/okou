import {
  NetworkActionsMenu,
  type PrivateNetworkResource,
} from "./remote-network-actions.tsx";
import type { ReactNode } from "react";
import { RemoteNetworkAccessSummary } from "./remote-network-scope.tsx";
import { useTranslation } from "react-i18next";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { sshConnections$ } from "../../signals/ssh.ts";
import { vncConnections$ } from "../../signals/vnc.ts";
import { nameCollator$ } from "../../signals/locale-formatters.ts";
import { sortRemoteHosts } from "../../lib/remote-resource-order.ts";
import type { ScopedCloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import { cn } from "@okouai/ui";
import { Link } from "../router/link.tsx";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { searchParams$ } from "../../signals/route.ts";
import { ChevronRight, Monitor, Terminal } from "lucide-react";
import { requestPrivateNetworkSettingsExit$ } from "../../signals/private-network-settings.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { CloudflareConnectorReferences } from "./cloudflare-connector-references.tsx";
export function RemoteNetworkSummary({
  resource,
  canManage,
}: {
  readonly resource: PrivateNetworkResource;
  readonly canManage: boolean;
}) {
  const { t } = useTranslation();
  const { kind, config } = resource;
  return (
    <section
      className="grid gap-6"
      aria-label={t(($) => {
        return config.scope === "personal"
          ? $.cloudflareAccess.personal
          : $.cloudflareAccess.organization;
      })}
    >
      <header className="flex min-w-0 items-center justify-between gap-3">
        <div className="grid min-w-0 gap-1">
          <h2 className="break-words text-lg font-semibold">{config.name}</h2>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return kind === "tailscale"
                ? $.tailscale.title
                : $.cloudflareAccess.title;
            })}
          </p>
        </div>
        {canManage && <NetworkActionsMenu resource={resource} />}
      </header>
      <dl className="grid grid-cols-[7.25rem_minmax(0,1fr)] gap-x-6 gap-y-4 text-sm">
        <RemoteNetworkAccessSummary scope={config.scope} />
        <dt className="text-muted-foreground">
          {t(($) => {
            return $.remoteControlSetup.networkCredentials;
          })}
        </dt>
        <dd>
          {t(($) => {
            return $.remoteControlSetup.securelySaved;
          })}
        </dd>
        {kind === "tailscale" && (
          <>
            <dt className="text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.allowedTags;
              })}
            </dt>
            <dd className="break-all">{config.tags.join(", ")}</dd>
          </>
        )}
      </dl>
      <RemoteNetworkConnections config={config} />
    </section>
  );
}
export function RemoteNetworkConnections({
  config,
  showHeading = true,
  standard = false,
}: {
  readonly config: ScopedCloudflareAccessConfig;
  readonly showHeading?: boolean;
  readonly standard?: boolean;
}) {
  const { t } = useTranslation();
  const collator = useGet(nameCollator$);
  const params = useGet(searchParams$);
  const ssh = useLoadable(sshConnections$);
  const vnc = useLoadable(vncConnections$);
  const hosts = [
    ...sortRemoteHosts(config.sshHosts, collator).map((host) => {
      return { ...host, protocol: "ssh" as const };
    }),
    ...sortRemoteHosts(config.vncHosts, collator).map((host) => {
      return { ...host, protocol: "vnc" as const };
    }),
  ];
  return (
    <section className="grid gap-3">
      {showHeading && (
        <h3
          className={
            standard
              ? "flex items-center gap-2 text-sm font-medium"
              : "text-base font-semibold"
          }
        >
          {t(($) => {
            return $.remoteControlSetup.linkedConnections;
          })}
          {standard && hosts.length > 0 && (
            <span
              aria-hidden
              className="rounded-full border border-divider bg-gray-50 px-2 text-xs font-medium tabular-nums text-muted-foreground"
            >
              {hosts.length}
            </span>
          )}
        </h3>
      )}
      {hosts.length === 0 && !config.customConnectors?.length && (
        <p
          className={
            standard
              ? "rounded-xl border border-dashed border-control-border/80 bg-gray-50 px-4 py-6 text-center text-sm text-muted-foreground"
              : "text-sm text-muted-foreground"
          }
        >
          {t(($) => {
            return standard
              ? $.privateNetworkSettings.noConnections
              : $.cloudflareAccess.unused;
          })}
        </p>
      )}
      {hosts.length > 0 && (
        <ul
          aria-label={t(($) => {
            return $.remoteControlSetup.linkedConnections;
          })}
          className={
            standard
              ? "divide-y divide-divider overflow-hidden rounded-xl border border-divider bg-card"
              : "divide-y divide-divider rounded-lg border border-divider"
          }
        >
          {hosts.map((host) => {
            const owned = host.protocol === "ssh" ? ssh : vnc;
            const canOpen =
              owned.state === "hasData" &&
              Boolean(
                owned.data?.some((item) => {
                  return item.id === host.id;
                }),
              );
            return (
              <RemoteNetworkConnectionItem
                key={`${host.protocol}:${host.id}`}
                host={host}
                canOpen={canOpen}
                params={params}
                standard={standard}
              />
            );
          })}
        </ul>
      )}
      <CloudflareConnectorReferences config={config} />
    </section>
  );
}

function RemoteNetworkConnectionItem({
  host,
  canOpen,
  params,
  standard,
}: {
  readonly host: {
    readonly protocol: "ssh" | "vnc";
    readonly id: string;
    readonly displayName: string;
  };
  readonly canOpen: boolean;
  readonly params: URLSearchParams;
  readonly standard: boolean;
}) {
  const { t } = useTranslation();
  const row = (
    <>
      <span
        className={
          standard
            ? "flex size-8 shrink-0 items-center justify-center rounded-lg border border-divider bg-gray-50 text-foreground"
            : "contents"
        }
      >
        {host.protocol === "ssh" ? (
          <Terminal size={16} aria-hidden />
        ) : (
          <Monitor size={16} aria-hidden />
        )}
      </span>
      <span className="min-w-0 flex-1 truncate font-medium">
        {host.displayName}
      </span>
      <span className="text-xs text-muted-foreground">
        {t(($) => {
          return host.protocol === "ssh" ? $.ssh.label : $.vnc.label;
        })}
      </span>
    </>
  );
  const rowClass = standard
    ? "flex min-w-0 items-center gap-3 px-3.5 py-2.5 text-sm"
    : "flex min-w-0 items-center gap-3 rounded-lg px-3 py-2 text-sm";
  return (
    <li aria-label={host.displayName}>
      {canOpen ? (
        <NetworkConnectionLink
          params={params}
          host={host}
          standard={standard}
          className={rowClass}
        >
          {row}
          <ChevronRight
            size={14}
            aria-hidden
            className="text-muted-foreground"
          />
        </NetworkConnectionLink>
      ) : (
        <div className={rowClass}>{row}</div>
      )}
    </li>
  );
}

function NetworkConnectionLink({
  params,
  host,
  standard,
  className,
  children,
}: {
  readonly params: URLSearchParams;
  readonly host: { readonly protocol: "ssh" | "vnc"; readonly id: string };
  readonly standard: boolean;
  readonly className: string;
  readonly children: ReactNode;
}) {
  const request = useSet(requestPrivateNetworkSettingsExit$);
  const signal = useGet(pageSignal$);
  const destination = remoteResourceSearchParams(
    params,
    host.protocol,
    host.id,
  );
  return (
    <Link
      pathname="/connectors"
      options={{ searchParams: destination }}
      onClick={
        standard
          ? (event) => {
              if (shouldHandleLinkClick(event)) {
                event.preventDefault();
                detach(
                  request({ type: "connection", params: destination }, signal),
                  Reason.DomCallback,
                );
              }
            }
          : undefined
      }
      className={cn(
        className,
        "hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-ring",
      )}
    >
      {children}
    </Link>
  );
}
