import { remoteServiceSchema } from "@okouai/api-contracts/validators/remote-device-approval";
import { serviceLabel } from "../okou-page/remote-service-permissions.tsx";
import { ChevronRight } from "lucide-react";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { auditEventHeading } from "./audit-labels.ts";
import {
  AuditOutcome,
  AuditResourceIcon,
  useAuditResourceLine,
  useAuditConnector,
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

export function useAuditEventPresentation(event: AuditEvent) {
  const { t } = useTranslation();
  const resource = useAuditResourceLine(event);
  const connector = useAuditConnector(event);
  const heading = auditEventHeading(event);
  const snapshot = event.details.displayName?.trim();
  if (event.type === "remote_device") {
    const title = deviceLabel(event, snapshot || resource.primary);
    return { title, heading, resource, context: null, grants: null };
  }
  const provider = connector?.label || resource.primary;
  const descriptions = event.details.permissions?.map((grant) => {
    const label = connector?.permissions
      .find((item) => {
        return item.name === grant.permission;
      })
      ?.description?.trim();
    return label && label !== grant.permission
      ? label.replace(/^Cloudflare API token group: /u, "")
      : null;
  });
  const grants = event.details.permissions;
  if (grants?.length && isGrant(event)) {
    return {
      title:
        grants.length === 1
          ? descriptions?.[0] || snapshot || provider
          : provider,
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
      grants: grants.map((grant, index) => {
        return { ...grant, label: descriptions?.[index] || grant.permission };
      }),
    };
  }
  const title =
    descriptions?.filter(Boolean).join(" · ") || snapshot || provider;
  return {
    title,
    heading,
    resource,
    context: title === provider ? null : provider,
    grants: null,
  };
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
  const summary = useAuditEventPresentation(event);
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
        "flex w-full items-center gap-3 border-t border-divider/40 px-4 py-3 text-left first:border-t-0 transition-colors focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        selected ? "bg-state-selected" : "hover:bg-state-hover",
      )}
    >
      <AuditResourceIcon event={event} />
      <span className="min-w-0 flex-1 truncate text-sm">
        {summary.grants ? (
          <>
            {summary.context} ·{" "}
            <span className="font-medium">{summary.heading}</span>
            {summary.title !== summary.context && <> · {summary.title}</>}
          </>
        ) : (
          <>
            {summary.heading} · {summary.context && <>{summary.context} · </>}
            <span className="font-medium">{summary.title}</span>
          </>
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
      <ChevronRight
        aria-hidden="true"
        className="size-4 shrink-0 text-muted-foreground"
      />
    </button>
  );
}
