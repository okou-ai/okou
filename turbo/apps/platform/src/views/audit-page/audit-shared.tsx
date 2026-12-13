import type {
  AuditActorType,
  AuditEvent,
  AuditOutcome,
} from "@okouai/api-contracts/contracts/audit-events";
import {
  Button,
  cn,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useLoadable } from "ccstate-react";
import {
  Ban,
  Bot,
  CheckCircle2,
  ChevronLeft,
  ChevronRight,
  CircleAlert,
  Laptop,
  Monitor,
  Plug,
  RefreshCw,
  Settings2,
  Smartphone,
  Terminal,
  UserRound,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  AUDIT_PAGE_SIZES,
  resolveEventPrimaryResource,
  type AuditPageSize,
} from "../../signals/audit-page/audit-page-model.ts";
import { assistantName$ } from "../../signals/branding.ts";
import { auditConnectorMetadata$ } from "../../signals/audit-page/audit-connector-metadata.ts";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "../okou-page/components/settings/custom-connector-icon.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import {
  auditActorText,
  auditConnectionKindText,
  auditOutcomeText,
} from "./audit-labels.ts";

async function awaitVoid(promise: Promise<unknown>): Promise<void> {
  await promise;
}

export function runAuditCommand(promise: Promise<unknown>): void {
  detach(awaitVoid(promise), Reason.DomCallback);
}

export function useAuditResourceLine(event: AuditEvent): {
  readonly primary: string;
  readonly line: string;
  readonly kindLabel: string | null;
  readonly secondary: string | null;
  readonly deleted: boolean;
} {
  const { t } = useTranslation();
  const resolved = resolveEventPrimaryResource(
    event,
    t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
    t(($) => {
      return $.auditHistory.fallbacks.remoteDevice;
    }),
  );
  const kindLabel = event.connectionKind
    ? auditConnectionKindText(event.connectionKind)
    : null;
  const parts = [resolved.name];
  if (resolved.secondary) {
    parts.push(resolved.secondary);
  } else if (kindLabel && event.type === "remote_device") {
    parts.push(kindLabel);
  }
  if (resolved.deleted) {
    parts.push(
      t(($) => {
        return $.auditHistory.deletedMarker;
      }),
    );
  }
  return {
    primary: resolved.name,
    line: parts.join(" · "),
    kindLabel,
    secondary: resolved.secondary,
    deleted: resolved.deleted,
  };
}

export function AuditResourceIcon({ event }: { readonly event: AuditEvent }) {
  const metadata = useLoadable(auditConnectorMetadata$);
  const connector =
    metadata.state === "hasData" && event.connectorSlug
      ? metadata.data.get(event.connectorSlug)
      : undefined;
  const resource = useAuditResourceLine(event);
  const Icon = (() => {
    if (event.type === "connector") {
      return Plug;
    }
    switch (event.connectionKind) {
      case "ssh": {
        return Terminal;
      }
      case "vnc": {
        return Monitor;
      }
      case "ios": {
        return Smartphone;
      }
      case "desktop":
      case null: {
        return Laptop;
      }
    }
  })();

  return (
    <span
      aria-hidden="true"
      title={connector?.label ?? resource.primary}
      className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
    >
      {event.type === "connector" && event.customConnectorId ? (
        <CustomConnectorIcon
          id={event.customConnectorId}
          displayName={event.customConnectorName ?? resource.primary}
          size={20}
        />
      ) : event.type === "connector" && connector ? (
        <ConnectorIcon icon={connector.icon} size={20} />
      ) : (
        <Icon className="size-4" />
      )}
    </span>
  );
}

export function AuditOutcome({ outcome }: { readonly outcome: AuditOutcome }) {
  useTranslation();
  const Icon =
    outcome === "success"
      ? CheckCircle2
      : outcome === "denied"
        ? Ban
        : CircleAlert;
  const toneClass =
    outcome === "success"
      ? "text-emerald-700 dark:text-emerald-400"
      : outcome === "denied"
        ? "text-amber-700 dark:text-amber-400"
        : "text-red-700 dark:text-red-400";

  return (
    <span className="inline-flex items-center gap-1.5 whitespace-nowrap text-xs text-foreground">
      <Icon className={cn("size-3.5 shrink-0", toneClass)} aria-hidden="true" />
      <span>{auditOutcomeText(outcome)}</span>
    </span>
  );
}

export function AuditActor({
  actorType,
}: {
  readonly actorType: AuditActorType;
}) {
  useTranslation();
  const assistantName = useGet(assistantName$);
  const Icon =
    actorType === "user" ? UserRound : actorType === "agent" ? Bot : Settings2;

  return (
    <span className="inline-flex items-center gap-1.5 whitespace-nowrap text-xs text-muted-foreground">
      <Icon className="size-3.5 shrink-0" aria-hidden="true" />
      <span>{auditActorText(actorType, assistantName)}</span>
    </span>
  );
}

function parseSizeValue(value: string | null): AuditPageSize | null {
  if (value === "25") {
    return 25;
  }
  if (value === "50") {
    return 50;
  }
  if (value === "100") {
    return 100;
  }
  return null;
}

export function AuditPaginationFooter({
  pageIndex,
  limit,
  count,
  hasNext,
  loading,
  compact = false,
  bordered = true,
  className,
  onPrevious,
  onNext,
  onPageSizeChange,
}: {
  readonly pageIndex: number;
  readonly limit: AuditPageSize;
  readonly count: number;
  readonly hasNext: boolean;
  readonly loading: boolean;
  readonly compact?: boolean;
  readonly bordered?: boolean;
  readonly className?: string;
  readonly onPrevious: () => void;
  readonly onNext: () => void;
  readonly onPageSizeChange: (size: AuditPageSize) => void;
}) {
  const { t } = useTranslation();
  const start = count === 0 ? 0 : pageIndex * limit + 1;
  const end = pageIndex * limit + count;
  const hasPrevious = pageIndex > 0;

  return (
    <footer
      className={cn(
        "flex flex-wrap items-center justify-between gap-3 bg-card",
        bordered && "border-t border-divider/50",
        compact ? "px-4 py-3" : "px-5 py-4",
        className,
      )}
    >
      <div className="flex items-center gap-2 text-xs text-muted-foreground">
        {loading && (
          <span
            role="status"
            aria-label={t(($) => {
              return $.auditHistory.pagination.loading;
            })}
            className="inline-flex items-center"
          >
            <RefreshCw className="size-3.5 animate-spin" aria-hidden="true" />
          </span>
        )}
        <span className="tabular-nums">
          {t(
            ($) => {
              return $.auditHistory.pagination.showing;
            },
            { start, end },
          )}
        </span>
        <span aria-hidden="true">·</span>
        <span>
          {t(($) => {
            return $.auditHistory.pagination.rows;
          })}
        </span>
        <Select
          value={String(limit)}
          onValueChange={(value) => {
            const parsed = parseSizeValue(value);
            if (parsed !== null && parsed !== limit) {
              onPageSizeChange(parsed);
            }
          }}
        >
          <SelectTrigger
            variant="neutral"
            aria-label={t(($) => {
              return $.auditHistory.pagination.rowsPerPage;
            })}
            className="h-8 w-16 min-w-0 px-2 text-xs"
          >
            <SelectValue>{String(limit)}</SelectValue>
          </SelectTrigger>
          <SelectContent align="start">
            {AUDIT_PAGE_SIZES.map((size) => {
              return (
                <SelectItem key={size} value={String(size)}>
                  {String(size)}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </div>
      <div className="flex items-center gap-1">
        <Button
          type="button"
          variant="quiet"
          size="sm"
          disabled={!hasPrevious || loading}
          onClick={onPrevious}
        >
          <ChevronLeft className="size-3.5" aria-hidden="true" />
          {t(($) => {
            return $.auditHistory.pagination.previous;
          })}
        </Button>
        <Button
          type="button"
          variant="neutral"
          size="sm"
          disabled={!hasNext || loading}
          onClick={onNext}
        >
          {t(($) => {
            return $.auditHistory.pagination.next;
          })}
          <ChevronRight className="size-3.5" aria-hidden="true" />
        </Button>
      </div>
    </footer>
  );
}
