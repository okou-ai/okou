import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { cn } from "@okouai/ui";
import { useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { auditConnectorMetadata$ } from "../../signals/audit-page/audit-connector-metadata.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { auditEventHeading } from "./audit-labels.ts";
import {
  AuditOutcome,
  AuditResourceIcon,
  useAuditResourceLine,
} from "./audit-shared.tsx";

export function useAuditEventPresentation(
  event: AuditEvent,
  formatters: AuditFormatters,
) {
  const { t } = useTranslation();
  const resource = useAuditResourceLine(event);
  const metadata = useLoadable(auditConnectorMetadata$);
  const connector =
    metadata.state === "hasData" && event.connectorSlug
      ? metadata.data.get(event.connectorSlug)
      : undefined;
  const heading = auditEventHeading(event);
  const deviceChange = event.action === "device.access_changed";
  const permissions = deviceChange
    ? []
    : event.details.permissions?.length
      ? event.details.permissions
      : event.details.permission
        ? [
            {
              permission: event.details.permission,
              action: null,
              expiresAt: undefined,
            },
          ]
        : [];
  const permissionItems = permissions.map((grant) => {
    const description = connector?.permissions
      .find((item) => {
        return item.name === grant.permission;
      })
      ?.description?.trim();
    const action =
      grant.action === "allow"
        ? t(($) => {
            return $.auditHistory.summary.permissionAllowed;
          })
        : grant.action === "deny"
          ? t(($) => {
              return $.auditHistory.summary.permissionDenied;
            })
          : grant.action === "default"
            ? t(($) => {
                return $.auditHistory.summary.permissionDefault;
              })
            : heading;
    const expiry = grant.expiresAt
      ? t(
          ($) => {
            return $.auditHistory.detail.expiresAt;
          },
          { date: formatters.fullDateTime.format(new Date(grant.expiresAt)) },
        )
      : grant.expiresAt === null && grant.action === "allow"
        ? t(($) => {
            return $.authorization.permission.durationOptions.always;
          })
        : null;
    return {
      name: grant.permission,
      title: description || grant.permission,
      subtitle: [
        action,
        expiry,
        resource.secondary,
        resource.deleted
          ? t(($) => {
              return $.auditHistory.deletedMarker;
            })
          : null,
      ]
        .filter(Boolean)
        .join(" · "),
    };
  });
  const snapshot = event.details.displayName?.trim();
  const title =
    permissionItems.length > 0
      ? permissionItems
          .map((item) => {
            return item.title;
          })
          .join(" · ")
      : deviceChange ||
          event.action.startsWith("account.") ||
          event.action.startsWith("connection.")
        ? snapshot || resource.primary
        : event.details.operation || resource.primary;
  const subtitle =
    permissionItems.length > 0
      ? permissionItems
          .map((item) => {
            return item.subtitle;
          })
          .join(" · ")
      : [
          heading,
          resource.kindLabel,
          event.details.expiresAt
            ? t(
                ($) => {
                  return $.auditHistory.detail.expiresAt;
                },
                {
                  date: formatters.fullDateTime.format(
                    new Date(event.details.expiresAt),
                  ),
                },
              )
            : null,
          resource.deleted
            ? t(($) => {
                return $.auditHistory.deletedMarker;
              })
            : null,
        ]
          .filter(Boolean)
          .join(" · ");
  return { title, subtitle, permissionItems, resource, heading };
}

export function AuditEventRow({
  event,
  formatters,
  selected,
  onSelect,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly selected: boolean;
  readonly onSelect: (eventId: string, trigger: HTMLElement) => void;
}) {
  const { t } = useTranslation();
  const summary = useAuditEventPresentation(event, formatters);
  return (
    <button
      type="button"
      aria-current={selected ? "true" : undefined}
      aria-label={t(
        ($) => {
          return $.auditHistory.inspectEventAriaLabel;
        },
        {
          event: `${summary.title} · ${summary.heading}`,
          resource: summary.resource.primary,
        },
      )}
      onClick={(clickEvent) => {
        onSelect(event.id, clickEvent.currentTarget);
      }}
      className={cn(
        "flex w-full items-center gap-3 border-t border-divider/40 px-4 py-2 text-left transition-colors focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        selected ? "bg-state-selected" : "hover:bg-state-hover",
      )}
    >
      <AuditResourceIcon event={event} />
      <span className="min-w-0 flex-1">
        {summary.permissionItems.length > 0 ? (
          summary.permissionItems.map((permission) => {
            return (
              <span key={permission.name} className="block not-first:mt-1.5">
                <span className="flex flex-wrap items-baseline gap-x-2">
                  <span
                    className={cn(
                      "min-w-0 max-w-full break-words text-[13px] font-medium text-foreground",
                      permission.title === permission.name &&
                        "break-all font-mono",
                    )}
                  >
                    {permission.title}
                  </span>
                  {permission.title !== permission.name && (
                    <code className="break-all text-[11px] text-muted-foreground">
                      {permission.name}
                    </code>
                  )}
                </span>
                <span
                  className="mt-0.5 block truncate text-xs text-muted-foreground"
                  title={permission.subtitle}
                >
                  {permission.subtitle}
                </span>
              </span>
            );
          })
        ) : (
          <span className="block truncate text-[13px] font-medium text-foreground">
            {summary.title}
          </span>
        )}
        {summary.permissionItems.length === 0 && (
          <span
            className="mt-0.5 block truncate text-xs text-muted-foreground"
            title={summary.subtitle}
          >
            {summary.subtitle}
          </span>
        )}
      </span>
      <span className="flex shrink-0 flex-col items-end gap-1">
        {event.outcome !== "success" && (
          <AuditOutcome outcome={event.outcome} />
        )}
        <time
          dateTime={event.occurredAt}
          title={formatters.fullDateTime.format(new Date(event.occurredAt))}
          className="font-mono text-[11px] tabular-nums text-muted-foreground"
        >
          {formatters.timeWithSeconds.format(new Date(event.occurredAt))}
        </time>
      </span>
    </button>
  );
}
