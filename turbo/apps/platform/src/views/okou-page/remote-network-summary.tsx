import { RemoteNetworkAccessSummary } from "./remote-network-scope.tsx";
import { useTranslation } from "react-i18next";
import { useGet, useLoadable } from "ccstate-react";
import { sshConnections$ } from "../../signals/ssh.ts";
import { vncConnections$ } from "../../signals/vnc.ts";
import { nameCollator$ } from "../../signals/locale-formatters.ts";
import { sortRemoteHosts } from "../../lib/remote-resource-order.ts";
import type { ScopedCloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import {
  cn,
  Button,
  IconButton,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { Link } from "../router/link.tsx";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { searchParams$ } from "../../signals/route.ts";
import { ChevronRight, Monitor, Terminal, Info } from "lucide-react";
import { CloudflareConnectorReferences } from "./cloudflare-connector-references.tsx";
export function RemoteNetworkSummary({
  config,
  kind,
  tags,
}: {
  readonly config: ScopedCloudflareAccessConfig;
  readonly kind: "tailscale" | "cloudflare";
  readonly tags?: readonly string[];
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-6">
      <header className="grid gap-2">
        <h2 className="break-words text-lg font-semibold">{config.name}</h2>
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return kind === "tailscale"
              ? $.tailscale.title
              : $.cloudflareAccess.title;
          })}
        </p>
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
        {tags && (
          <>
            <dt className="text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.allowedTags;
              })}
            </dt>
            <dd className="break-all">{tags.join(", ")}</dd>
          </>
        )}
      </dl>
      <RemoteNetworkConnections config={config} />
    </div>
  );
}
export function RemoteNetworkConnections({
  config,
  showHeading = true,
}: {
  readonly config: ScopedCloudflareAccessConfig;
  readonly showHeading?: boolean;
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
    <section
      className={
        showHeading ? "grid gap-3 border-y border-divider py-5" : "grid gap-3"
      }
    >
      {showHeading && (
        <h3 className="text-base font-semibold">
          {t(($) => {
            return $.remoteControlSetup.linkedConnections;
          })}
        </h3>
      )}
      {hosts.length === 0 && !config.customConnectors?.length && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.cloudflareAccess.unused;
          })}
        </p>
      )}
      {hosts.length > 0 && (
        <ul
          aria-label={t(($) => {
            return $.remoteControlSetup.linkedConnections;
          })}
          className="divide-y divide-divider rounded-lg border border-divider"
        >
          {hosts.map((host) => {
            const owned = host.protocol === "ssh" ? ssh : vnc;
            const canOpen =
              owned.state === "hasData" &&
              owned.data?.some((item) => {
                return item.id === host.id;
              });
            const row = (
              <>
                {host.protocol === "ssh" ? (
                  <Terminal size={16} aria-hidden />
                ) : (
                  <Monitor size={16} aria-hidden />
                )}
                <span className="min-w-0 flex-1 truncate">
                  {host.displayName}
                </span>
                <span className="text-xs text-muted-foreground">
                  {t(($) => {
                    return host.protocol === "ssh" ? $.ssh.label : $.vnc.label;
                  })}
                </span>
              </>
            );
            const rowClass =
              "flex min-w-0 items-center gap-3 rounded-lg px-3 py-2 text-sm";
            return (
              <li
                key={`${host.protocol}:${host.id}`}
                aria-label={host.displayName}
              >
                {canOpen ? (
                  <Link
                    pathname="/connectors"
                    options={{
                      searchParams: remoteResourceSearchParams(
                        params,
                        host.protocol,
                        host.id,
                      ),
                    }}
                    className={cn(
                      rowClass,
                      "hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-ring",
                    )}
                  >
                    {row}
                    <ChevronRight
                      size={14}
                      aria-hidden
                      className="text-muted-foreground"
                    />
                  </Link>
                ) : (
                  <div className={rowClass}>{row}</div>
                )}
              </li>
            );
          })}
        </ul>
      )}
      <CloudflareConnectorReferences config={config} />
    </section>
  );
}

export function RemoteNetworkDeleteAction({
  label,
  disabled,
  disabledReason,
  onClick,
}: {
  readonly label: string;
  readonly disabled: boolean;
  readonly disabledReason?: string;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-1">
      <Button
        type="button"
        variant="neutral"
        disabled={disabled}
        onClick={onClick}
      >
        {label}
      </Button>
      {disabled && (
        <Popover>
          <PopoverTrigger
            render={
              <IconButton
                type="button"
                aria-label={t(($) => {
                  return $.remoteControlSetup.networkDeleteInfo;
                })}
                className="size-7 text-muted-foreground"
              />
            }
          >
            <Info size={16} aria-hidden />
          </PopoverTrigger>
          <PopoverContent
            aria-label={label}
            className="w-80 max-w-[calc(100vw-2rem)] text-sm leading-6"
          >
            {disabledReason ??
              t(($) => {
                return $.vnc.native.inUse;
              })}
          </PopoverContent>
        </Popover>
      )}
    </div>
  );
}
