import { Collapsible } from "@base-ui/react/collapsible";
import { remoteServiceSchema } from "@okouai/api-contracts/validators/remote-device-approval";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { Badge, cn } from "@okouai/ui";
import { ChevronDown, MessageSquare } from "lucide-react";
import { useTranslation } from "react-i18next";
import { nowDate } from "../../lib/time.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { serviceLabel } from "../okou-page/remote-service-permissions.tsx";
import { AuditEventDetail } from "./audit-event-detail.tsx";
import { auditConnectionKindText, auditEventHeading } from "./audit-labels.ts";
import {
  AUDIT_ROW_CLASS,
  AUDIT_ROW_TRIGGER_CLASS,
  AuditOutcome,
  AuditResourceIcon,
  useAuditConnector,
  useAuditResource,
} from "./audit-shared.tsx";

function deviceLabel(event: AuditEvent, fallback: string) {
  const service = remoteServiceSchema.safeParse(event.details.permission);
  return service.success
    ? [fallback, serviceLabel(service.data)].join(" · ")
    : fallback;
}

function isGrant(event: AuditEvent) {
  return (
    event.action === "permission.changed" &&
    event.details.permissions?.every((grant) => {
      return grant.action === "allow";
    })
  );
}

// Catalog descriptions are written as sentences; a row title is a name.
export function permissionName(description: string | undefined) {
  const trimmed = description
    ?.trim()
    .replace(/^Cloudflare API token group: /u, "")
    .replace(/[.。]$/u, "");
  return trimmed && trimmed.length > 0 ? trimmed : null;
}

/** The earliest end of a temporary grant, or null when the access is open-ended. */
function accessExpiry(event: AuditEvent): string | null {
  const ends = [
    event.details.expiresAt,
    ...(event.details.permissions ?? []).map((grant) => {
      return grant.expiresAt;
    }),
  ].filter((value): value is string => {
    return typeof value === "string";
  });
  let earliest: string | null = null;
  for (const end of ends) {
    if (earliest === null || Date.parse(end) < Date.parse(earliest)) {
      earliest = end;
    }
  }
  return earliest;
}

/**
 * One grammar for every row: the title names what was granted or changed --
 * the permissions, the account or the device -- and the second line says what
 * happened, where, and in which conversation.
 */
function useAuditEventPresentation(event: AuditEvent) {
  const { t } = useTranslation();
  const resource = useAuditResource(event);
  const connector = useAuditConnector(event);
  const heading = auditEventHeading(event);
  const snapshot = event.details.displayName?.trim() || null;
  if (event.type === "remote_device") {
    return {
      title:
        event.action === "device.access_limit_changed"
          ? t(($) => {
              return $.settings.workspace.security.computerLimit;
            })
          : deviceLabel(event, snapshot || resource.primary),
      heading,
      resource,
      context: event.connectionKind
        ? auditConnectionKindText(event.connectionKind)
        : null,
      account: null,
      grants: null,
    };
  }
  const provider = resource.primary;
  const grants = event.details.permissions?.map((grant) => {
    const label = permissionName(
      connector?.permissions.find((item) => {
        return item.name === grant.permission;
      })?.description,
    );
    return {
      ...grant,
      label: label && label !== grant.permission ? label : grant.permission,
    };
  });
  if (grants?.length && isGrant(event)) {
    return {
      title: grants
        .map((grant) => {
          return grant.label;
        })
        .join(", "),
      heading:
        grants.length === 1
          ? t(($) => {
              return $.auditHistory.eventTitles.permissionGranted;
            })
          : t(
              ($) => {
                return $.auditHistory.eventTitles.permissionsGranted;
              },
              { total: grants.length },
            ),
      resource,
      context: provider,
      account: snapshot,
      grants,
    };
  }
  const title = snapshot || provider;
  return {
    title,
    heading,
    resource,
    context: title === provider ? null : provider,
    account: null,
    grants: null,
  };
}

export type AuditEventPresentation = ReturnType<
  typeof useAuditEventPresentation
>;

function ExpiryBadge({
  expiresAt,
  formatters,
  className,
}: {
  readonly expiresAt: string;
  readonly formatters: AuditFormatters;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  const end = new Date(expiresAt);
  const current = nowDate();
  const expired = end.getTime() <= current.getTime();
  const sameDay =
    formatters.dayKey.format(end) === formatters.dayKey.format(current);
  return (
    <Badge
      className={cn(
        "shrink-0 text-xs font-normal",
        expired ? "text-muted-foreground" : "text-foreground",
        className,
      )}
    >
      {expired
        ? t(($) => {
            return $.auditHistory.detail.expired;
          })
        : t(
            ($) => {
              return $.auditHistory.detail.expiresAt;
            },
            {
              date: sameDay
                ? formatters.time.format(end)
                : formatters.shortDateTime.format(end),
            },
          )}
    </Badge>
  );
}

export function AuditEventRow({
  event,
  formatters,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const summary = useAuditEventPresentation(event);
  const expiresAt = accessExpiry(event);
  const where = [summary.heading, summary.context].filter(Boolean).join(" · ");
  const hasDeviceKind =
    event.type === "remote_device" && summary.context !== null;
  const threadTitle = event.threadId ? event.threadTitle?.trim() : null;

  return (
    <Collapsible.Root
      data-audit-event-id={event.id}
      className={AUDIT_ROW_CLASS}
    >
      <Collapsible.Trigger className={AUDIT_ROW_TRIGGER_CLASS}>
        <AuditResourceIcon event={event} name={summary.resource.primary} />
        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
          <span className="flex min-w-0 items-center gap-2">
            {/* A phone wraps the title rather than cutting a permission's name
              to a few letters. */}
            <span className="text-sm font-medium text-foreground max-sm:line-clamp-2 max-sm:break-words sm:truncate">
              {summary.title}
            </span>
            {expiresAt && (
              <ExpiryBadge
                expiresAt={expiresAt}
                formatters={formatters}
                className="max-sm:hidden"
              />
            )}
          </span>
          {/* Parts sit a space-width apart, so the conversation's icon keeps
            the rhythm of the dots between them. */}
          {/* A phone keeps the title whole and moves the expiry after these
            parts, wrapping it to its own line when they fill the row. */}
          <span
            className={cn(
              "flex min-w-0 items-center gap-1 text-xs text-muted-foreground max-sm:gap-y-1",
              hasDeviceKind ? "flex-wrap" : "max-sm:flex-wrap",
            )}
          >
            {/* The recorded kind only appears here. Keep it readable even
              when the conversation needs its own line. */}
            <span
              className={cn(
                "min-w-0",
                hasDeviceKind ? "wrap-anywhere" : "truncate",
              )}
            >
              {where}
            </span>
            {threadTitle && (
              <span className="flex min-w-0 shrink-[100] items-center gap-1 max-sm:hidden">
                <span aria-hidden="true">·</span>
                <MessageSquare className="size-3 shrink-0" aria-hidden="true" />
                <span className="min-w-0 truncate">{threadTitle}</span>
              </span>
            )}
            {expiresAt && (
              <ExpiryBadge
                expiresAt={expiresAt}
                formatters={formatters}
                className="sm:hidden"
              />
            )}
          </span>
        </span>
        <span className="flex shrink-0 items-center gap-2">
          {event.outcome !== "success" && (
            <AuditOutcome outcome={event.outcome} />
          )}
          <time
            dateTime={event.occurredAt}
            className="text-xs tabular-nums text-muted-foreground"
          >
            {formatters.time.format(new Date(event.occurredAt))}
          </time>
          {/* A phone gives the chevron's width to the title; the panel that
            opens below the row shows its state. */}
          <ChevronDown
            className="size-4 text-muted-foreground max-sm:hidden group-data-panel-open:rotate-180 motion-safe:transition-transform motion-safe:duration-200"
            aria-hidden="true"
          />
        </span>
      </Collapsible.Trigger>
      {/* Base UI measures the panel and keeps it mounted until the close
        transition ends. Reduced motion opens and closes in one step. */}
      <Collapsible.Panel className="h-[var(--collapsible-panel-height)] overflow-hidden data-ending-style:h-0 data-starting-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out">
        <AuditEventDetail
          event={event}
          summary={summary}
          formatters={formatters}
          onFilterByRun={onFilterByRun}
        />
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}
