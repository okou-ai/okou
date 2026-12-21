import { Collapsible } from "@base-ui/react/collapsible";
import {
  connectorAccountEffectiveLabel,
  connectorAccountTargetKey,
} from "@okouai/api-contracts/validators/connector-accounts";
import { currentServiceAction } from "@okouai/api-contracts/validators/remote-device-approval";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-contracts";
import { Button, Skeleton, surfaceVariants } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { ChevronDown, Laptop } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import {
  auditPermissionConnectors$,
  auditPermissionQuery$,
  mountAuditPermissions$,
  retryAuditPermissions$,
  type AuditPermissionConnector,
} from "../../signals/audit-page/audit-permissions.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import {
  deviceAccessAllowed,
  remoteDeviceDirectory$,
  composerRemoteDeviceClock$,
  mountComposerRemoteDeviceExpiry$,
} from "../../signals/remote-devices.ts";
import { isActiveUserPermissionGrant } from "../../signals/user-permission-grants.ts";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "../okou-page/components/settings/custom-connector-icon.tsx";
import { useDeviceExpiry } from "../okou-page/remote-device-directory.tsx";
import { serviceLabel } from "../okou-page/remote-service-permissions.tsx";
import { matchesTemplateQuery } from "../okou-page/template-search.ts";
import { ExpiryText } from "./audit-event-detail.tsx";
import { permissionName } from "./audit-event-row.tsx";

function PermissionError() {
  const { t } = useTranslation();
  const retry = useSet(retryAuditPermissions$);
  return (
    <div
      role="alert"
      className="flex flex-wrap items-center justify-center gap-3 py-4 text-sm"
    >
      {t(($) => {
        return $.auditHistory.current.error;
      })}
      <Button
        type="button"
        variant="neutral"
        size="sm"
        onClick={() => {
          retry();
        }}
      >
        {t(($) => {
          return $.auditHistory.states.tryAgain;
        })}
      </Button>
    </div>
  );
}

function PermissionRow({
  icon,
  name,
  summary,
  children,
}: {
  readonly icon: ReactNode;
  readonly name: string;
  readonly summary: string;
  readonly children: ReactNode;
}) {
  return (
    <Collapsible.Root className="not-first:before:mx-3 not-first:before:block not-first:before:h-px not-first:before:bg-divider/50">
      <Collapsible.Trigger className="group flex w-full items-center gap-3 rounded-xl px-3 py-3 text-left outline-none transition-colors hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring max-sm:gap-2.5 max-sm:px-2.5">
        <span
          aria-hidden="true"
          className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
        >
          {icon}
        </span>
        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
          <span className="truncate text-sm font-medium">{name}</span>
          {/* The summary stays when the row opens, so the name and the row
            keep their place and only the panel below moves. */}
          <span className="truncate text-xs text-muted-foreground">
            {summary}
          </span>
        </span>
        <ChevronDown
          aria-hidden="true"
          className="size-4 shrink-0 text-muted-foreground group-data-panel-open:rotate-180 motion-safe:transition-transform motion-safe:duration-200"
        />
      </Collapsible.Trigger>
      {/* The activity rows' panel: Base UI measures it and keeps it mounted
        until the close transition ends. Its padding sits inside, so a closed
        panel collapses to nothing. */}
      <Collapsible.Panel className="h-[var(--collapsible-panel-height)] overflow-hidden data-ending-style:h-0 data-starting-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out">
        <div className="px-3 pb-3 pt-1 text-sm sm:pl-14">{children}</div>
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function AccessLine({
  label,
  expiresAt,
  formatters,
}: {
  readonly label: string;
  readonly expiresAt: string | null;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1 py-1">
      <span className="min-w-0 flex-1 wrap-anywhere">{label}</span>
      <span className="text-xs text-muted-foreground">
        {expiresAt ? (
          <ExpiryText expiresAt={expiresAt} formatters={formatters} />
        ) : (
          t(($) => {
            return $.connectors.permissions.always;
          })
        )}
      </span>
    </div>
  );
}

function ConnectorDetails({
  entry,
  formatters,
}: {
  readonly entry: AuditPermissionConnector;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const details = useLoadable(entry.details$);
  const clock = useGet(composerRemoteDeviceClock$);
  const mountExpiry = useSet(mountComposerRemoteDeviceExpiry$);
  if (details.state === "hasError") {
    return <PermissionError />;
  }
  if (details.state === "loading") {
    // The account heading and its line, so the panel does not grow when the
    // first of them arrives.
    return (
      <div>
        <div className="flex h-4 items-center">
          <Skeleton className="h-3 w-14" />
        </div>
        <div className="flex h-7 items-center">
          <Skeleton className="h-3.5 w-1/3" />
        </div>
      </div>
    );
  }
  const time = now();
  const { accounts, rules } = details.data;
  const active = accounts.filter((account) => {
    return account.enabled && isActiveUserPermissionGrant(account, time);
  });
  if (!active.length) {
    return (
      <p className="text-muted-foreground">
        {t(($) => {
          return $.auditHistory.current.empty;
        })}
      </p>
    );
  }
  const allowed = rules?.flatMap(
    ({ name, description, grant, defaultAction }) => {
      const override =
        grant && isActiveUserPermissionGrant(grant, time) ? grant : undefined;
      if ((override?.action ?? defaultAction) !== "allow") {
        return [];
      }
      const label =
        name === UNKNOWN_PERMISSION_GRANT
          ? t(($) => {
              return $.connectors.permissions.otherEndpoints;
            })
          : (permissionName(description) ?? name);
      return [{ name, label, expiresAt: override?.expiresAt ?? null }];
    },
  );
  const nextExpiry = [...active, ...(allowed ?? [])]
    .flatMap(({ expiresAt }) => {
      return expiresAt ? [expiresAt] : [];
    })
    .sort()[0];
  return (
    <>
      {nextExpiry && (
        <time
          hidden
          key={`${nextExpiry}:${clock}`}
          dateTime={nextExpiry}
          ref={mountExpiry}
        />
      )}
      <h4 className="text-xs text-muted-foreground">
        {t(($) => {
          return $.auditHistory.detail.account;
        })}
      </h4>
      {entry.accounts.map((account) => {
        const policy = active.find((item) => {
          return item.connectionId === account.connectionId;
        });
        return (
          policy && (
            <AccessLine
              key={account.connectionId}
              label={connectorAccountEffectiveLabel(
                account,
                t(($) => {
                  return $.connectors.accounts.fallbackUnnamed;
                }),
              )}
              expiresAt={policy.expiresAt}
              formatters={formatters}
            />
          )
        );
      })}
      {allowed && (
        <>
          <h4 className="mt-3 text-xs text-muted-foreground">
            {t(($) => {
              return $.auditHistory.detail.permissions;
            })}
          </h4>
          {allowed.length ? (
            allowed.map((item) => {
              return (
                <AccessLine
                  key={item.name}
                  label={item.label}
                  expiresAt={item.expiresAt}
                  formatters={formatters}
                />
              );
            })
          ) : (
            <p className="pt-1">
              {t(($) => {
                return $.auditHistory.current.noActions;
              })}
            </p>
          )}
        </>
      )}
    </>
  );
}

function PermissionGroup({
  title,
  rows,
}: {
  readonly title: string;
  readonly rows: readonly ReactNode[];
}) {
  if (!rows.length) {
    return null;
  }
  return (
    <section>
      <h3 className="mb-3 text-sm font-medium text-muted-foreground">
        {title}
      </h3>
      <div
        className={surfaceVariants({
          className: "overflow-hidden p-2 max-sm:p-1",
        })}
      >
        {rows}
      </div>
    </section>
  );
}

function useDeviceRows(formatters: AuditFormatters, query: string) {
  const { t } = useTranslation();
  const devices = useLoadable(remoteDeviceDirectory$);
  const directory = devices.state === "hasData" ? devices.data : undefined;
  const expiry = useDeviceExpiry(directory);
  const time = now();
  const permitted =
    directory?.flatMap((device) => {
      const services =
        device.services
          ?.filter((policy) => {
            return currentServiceAction(policy, time) === "allow";
          })
          .map((policy) => {
            return {
              label: serviceLabel(policy.service),
              expiresAt: policy.expiresAt,
            };
          }) ??
        (deviceAccessAllowed(device, time)
          ? [
              {
                label: t(($) => {
                  return $.auditHistory.detail.access;
                }),
                expiresAt: device.accessExpiresAt,
              },
            ]
          : []);
      return services.length ? [{ device, services }] : [];
    }) ?? [];
  const deviceRows = permitted.flatMap(({ device, services }) => {
    const labels = services.map(({ label }) => {
      return label;
    });
    if (!matchesTemplateQuery(query, device.displayName, labels)) {
      return [];
    }
    return [
      <PermissionRow
        key={device.id}
        name={device.displayName}
        icon={<Laptop className="size-4" />}
        summary={labels.join(" · ")}
      >
        {services.map(({ label, expiresAt }) => {
          return (
            <AccessLine
              key={label}
              label={label}
              expiresAt={expiresAt}
              formatters={formatters}
            />
          );
        })}
      </PermissionRow>,
    ];
  });
  return {
    devices,
    directory,
    expiry,
    deviceRows,
    hasDevices: permitted.length > 0,
  };
}

export function AuditPermissions({
  formatters,
}: {
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountAuditPermissions$);
  const connectors = useLoadable(auditPermissionConnectors$);
  const query = useGet(auditPermissionQuery$);
  const { devices, directory, expiry, deviceRows, hasDevices } = useDeviceRows(
    formatters,
    query,
  );
  const entries = connectors.state === "hasData" ? connectors.data : null;
  const error = connectors.state === "hasError" || devices.state === "hasError";
  const loading = connectors.state === "loading" || devices.state === "loading";
  const fallbackUnnamed = t(($) => {
    return $.connectors.accounts.fallbackUnnamed;
  });
  const connectorRows =
    entries?.flatMap((entry) => {
      const { target } = entry;
      const accounts = entry.accounts.map((account) => {
        return connectorAccountEffectiveLabel(account, fallbackUnnamed);
      });
      // A connector answers to its name, its initials, an account or its slug.
      const terms =
        target.kind === "custom"
          ? accounts
          : [...accounts, target.connectorSlug];
      if (!matchesTemplateQuery(query, entry.label, terms)) {
        return [];
      }
      return [
        <PermissionRow
          key={connectorAccountTargetKey(target)}
          name={entry.label}
          icon={
            target.kind === "custom" ? (
              <CustomConnectorIcon
                id={target.customConnectorId}
                displayName={entry.label}
                size={20}
              />
            ) : (
              <ConnectorIcon icon={entry.icon ?? undefined} size={20} />
            )
          }
          summary={accounts.join(" · ")}
        >
          <ConnectorDetails entry={entry} formatters={formatters} />
        </PermissionRow>,
      ];
    }) ?? [];
  const loaded = !error && entries !== null && directory !== undefined;
  const empty = loaded && entries.length === 0 && !hasDevices;
  const unmatched =
    loaded && !empty && !connectorRows.length && !deviceRows.length;
  return (
    <div ref={mount} className="flex flex-col gap-6" aria-busy={loading}>
      {expiry}
      {error && <PermissionError />}
      {loading && (
        <div
          role="status"
          aria-label={t(($) => {
            return $.connectors.permissions.loading;
          })}
        >
          <Skeleton className="h-16 w-full" />
        </div>
      )}
      {(empty || unmatched) && (
        <p
          role="status"
          className={surfaceVariants({
            className: "py-16 text-center text-sm text-muted-foreground",
          })}
        >
          {empty
            ? t(($) => {
                return $.auditHistory.current.empty;
              })
            : t(($) => {
                return $.auditHistory.current.noResults;
              })}
        </p>
      )}
      <PermissionGroup
        title={t(($) => {
          return $.auditHistory.tabs.connectors;
        })}
        rows={connectorRows}
      />
      <PermissionGroup
        title={t(($) => {
          return $.auditHistory.tabs.remoteDevices;
        })}
        rows={deviceRows}
      />
    </div>
  );
}
