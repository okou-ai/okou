import { Collapsible } from "@base-ui/react/collapsible";
import {
  connectorAccountEffectiveLabel,
  connectorAccountTargetKey,
} from "@okouai/api-contracts/validators/connector-accounts";
import { currentServiceAction } from "@okouai/api-contracts/validators/remote-device-approval";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-contracts";
import { Button, Skeleton, surfaceVariants } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { ChevronDown, Laptop, Smartphone } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import {
  auditPermissionConnectors$,
  auditPermissionQuery$,
  mountAuditPermissions$,
  retryAuditPermissions$,
  setAuditPermissionQuery$,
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
import {
  emptySearchImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import { matchesTemplateQuery } from "../okou-page/template-search.ts";
import {
  DETAIL_GRID_CLASS,
  DetailRow,
  ExpiryText,
} from "./audit-event-detail.tsx";
import { permissionName } from "./audit-event-row.tsx";
import {
  AUDIT_PERMISSION_SEARCH_ID,
  AUDIT_ROW_CLASS,
  AUDIT_ROW_TRIGGER_CLASS,
  AuditRowsSkeleton,
  AuditStateSurface,
  ViewConnectorsLink,
} from "./audit-shared.tsx";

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
    <Collapsible.Root className={AUDIT_ROW_CLASS}>
      <Collapsible.Trigger className={AUDIT_ROW_TRIGGER_CLASS}>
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
        <div className="px-3 pb-4 pt-1 text-sm max-sm:px-2.5 sm:pl-14">
          {children}
        </div>
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

interface AccessItem {
  readonly key: string;
  readonly label: string;
  readonly expiresAt: string | null;
}

/**
 * The activity panel's permission list. Open-ended access needs no label; a
 * temporary one says when it ends, once when every item ends together.
 */
function AccessList({
  items,
  formatters,
}: {
  readonly items: readonly AccessItem[];
  readonly formatters: AuditFormatters;
}) {
  const first = items[0]?.expiresAt ?? null;
  const shared = items.every((item) => {
    return item.expiresAt === first;
  })
    ? first
    : null;
  return (
    <>
      <ul className="flex flex-col gap-1.5">
        {items.map((item) => {
          return (
            <li
              key={item.key}
              className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5"
            >
              <span className="min-w-0 wrap-anywhere text-foreground">
                {item.label}
              </span>
              {!shared && item.expiresAt && (
                <ExpiryText
                  expiresAt={item.expiresAt}
                  formatters={formatters}
                />
              )}
            </li>
          );
        })}
      </ul>
      {shared && (
        <p className="mt-1.5">
          <ExpiryText expiresAt={shared} formatters={formatters} />
        </p>
      )}
    </>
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
    // The account row it stands for, so the panel does not grow when the
    // row arrives.
    return (
      <div className={DETAIL_GRID_CLASS}>
        <div className="flex h-5 items-center">
          <Skeleton className="h-3 w-14" />
        </div>
        <div className="flex h-5 items-center">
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
      {/* The activity panel's grid: labels in one column, values in the next. */}
      <dl className={DETAIL_GRID_CLASS}>
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.account;
          })}
        >
          <AccessList
            items={entry.accounts.flatMap((account) => {
              const policy = active.find((item) => {
                return item.connectionId === account.connectionId;
              });
              return policy
                ? [
                    {
                      key: account.connectionId,
                      label: connectorAccountEffectiveLabel(
                        account,
                        t(($) => {
                          return $.connectors.accounts.fallbackUnnamed;
                        }),
                      ),
                      expiresAt: policy.expiresAt,
                    },
                  ]
                : [];
            })}
            formatters={formatters}
          />
        </DetailRow>
        {allowed && (
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.permissions;
            })}
          >
            {allowed.length ? (
              <AccessList
                items={allowed.map(({ name, label, expiresAt }) => {
                  return { key: name, label, expiresAt };
                })}
                formatters={formatters}
              />
            ) : (
              <span className="text-muted-foreground">
                {t(($) => {
                  return $.auditHistory.current.noActions;
                })}
              </span>
            )}
          </DetailRow>
        )}
      </dl>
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
                  return $.auditHistory.detail.accessAllowed;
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
        icon={
          device.connections[0]?.kind === "android" ? (
            <Smartphone className="size-4" />
          ) : (
            <Laptop className="size-4" />
          )
        }
        summary={labels.join(" · ")}
      >
        <dl className={DETAIL_GRID_CLASS}>
          {/* Per-service grants are permissions, as on a connector; a device
            without them has a single allowed access. */}
          <DetailRow
            label={
              device.services
                ? t(($) => {
                    return $.auditHistory.detail.permissions;
                  })
                : t(($) => {
                    return $.auditHistory.detail.access;
                  })
            }
          >
            <AccessList
              items={services.map(({ label, expiresAt }) => {
                return { key: label, label, expiresAt };
              })}
              formatters={formatters}
            />
          </DetailRow>
        </dl>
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

function useConnectorRows(
  entries: readonly AuditPermissionConnector[] | null,
  formatters: AuditFormatters,
  query: string,
) {
  const { t } = useTranslation();
  const fallbackUnnamed = t(($) => {
    return $.connectors.accounts.fallbackUnnamed;
  });
  return (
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
    }) ?? []
  );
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
  const setQuery = useSet(setAuditPermissionQuery$);
  const retry = useSet(retryAuditPermissions$);
  const { devices, directory, expiry, deviceRows, hasDevices } = useDeviceRows(
    formatters,
    query,
  );
  const entries = connectors.state === "hasData" ? connectors.data : null;
  const error = connectors.state === "hasError" || devices.state === "hasError";
  const loading = connectors.state === "loading" || devices.state === "loading";
  const connectorRows = useConnectorRows(entries, formatters, query);
  const loaded = !error && entries !== null && directory !== undefined;
  const empty = loaded && entries.length === 0 && !hasDevices;
  const unmatched =
    loaded && !empty && !connectorRows.length && !deviceRows.length;
  return (
    <div ref={mount} className="flex flex-col gap-6" aria-busy={loading}>
      {expiry}
      {/* The activity tabs' states, so switching tabs never changes how
        loading, failure or an empty list looks. */}
      {error && (
        <AuditStateSurface
          role="alert"
          title={t(($) => {
            return $.auditHistory.current.error;
          })}
        >
          <Button
            type="button"
            variant="neutral"
            size="sm"
            className="mt-4"
            onClick={() => {
              retry();
            }}
          >
            {t(($) => {
              return $.auditHistory.states.tryAgain;
            })}
          </Button>
        </AuditStateSurface>
      )}
      {!error && loading && (
        <AuditRowsSkeleton
          label={t(($) => {
            return $.connectors.permissions.loading;
          })}
        />
      )}
      {empty && (
        <AuditStateSurface
          role="status"
          image={noConnectorImg}
          title={t(($) => {
            return $.auditHistory.current.empty;
          })}
        >
          <ViewConnectorsLink />
        </AuditStateSurface>
      )}
      {unmatched && (
        <AuditStateSurface
          role="status"
          image={emptySearchImg}
          title={t(($) => {
            return $.auditHistory.current.noResults;
          })}
        >
          <Button
            type="button"
            variant="neutral"
            size="sm"
            className="mt-4"
            onClick={(event) => {
              // This button unmounts with the state it sits in, so hand focus
              // to the field the next query is typed into.
              event.currentTarget.ownerDocument
                .getElementById(AUDIT_PERMISSION_SEARCH_ID)
                ?.focus();
              setQuery("");
            }}
          >
            {t(($) => {
              return $.artifacts.library.clearSearch;
            })}
          </Button>
        </AuditStateSurface>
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
