import { Collapsible } from "@base-ui/react/collapsible";
import type { AuditAction } from "@okouai/api-contracts/contracts/audit-events";
import {
  Badge,
  Button,
  cn,
  SegmentControl,
  SegmentControlItem,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { CalendarClock, Filter, RefreshCw, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  actionsForAuditType,
  AUDIT_TIME_RANGES,
  formatConnectorSlug,
  formatShortId,
  parseAuditActionFilter,
  parseAuditActorFilter,
  parseAuditOutcomeFilter,
  parseResourceKey,
  type AuditActionFilter,
  type AuditActorFilter,
  type AuditFilters,
  type AuditOutcomeFilter,
  type AuditResourceOption,
  type AuditTimeRange,
  type AuditTypeFilter,
} from "../../signals/audit-page/audit-page-model.ts";
import {
  clearAuditThreadFilter$,
  refreshAuditPage$,
  setAuditActionFilter$,
  setAuditActorFilter$,
  setAuditOutcomeFilter$,
  setAuditResourceFilter$,
  setAuditRunFilter$,
  setAuditTimeRange$,
  setAuditTypeFilter$,
} from "../../signals/audit-page/audit-page-signals.ts";
import { assistantName$ } from "../../signals/branding.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  PAGE_TOOLBAR_LABEL_CLASS,
  PAGE_TOOLBAR_TRIGGER_CLASS,
} from "../components/page-toolbar.ts";
import {
  auditActionFilterLabel,
  auditActorText,
  auditOutcomeText,
  auditTimeRangeText,
} from "./audit-labels.ts";
import { runAuditCommand } from "./audit-shared.tsx";

function isAuditTimeRange(value: string): value is AuditTimeRange {
  return (
    value === "any" || value === "24h" || value === "7d" || value === "30d"
  );
}

function isAuditTypeFilter(value: unknown): value is AuditTypeFilter {
  return value === "all" || value === "connector" || value === "remote_device";
}

function resolveSelectedResourceLabel(
  resourceKey: string,
  options: readonly AuditResourceOption[],
  allLabel: string,
  fallbackConnector: string,
  fallbackDevice: string,
): string {
  if (resourceKey === "all") {
    return allLabel;
  }
  const matched = options.find((option) => {
    return option.key === resourceKey;
  });
  if (matched) {
    return matched.label;
  }
  const parsed = parseResourceKey(resourceKey);
  if (!parsed) {
    return allLabel;
  }
  if (parsed.kind === "connector") {
    return formatConnectorSlug(parsed.value);
  }
  const prefix =
    parsed.kind === "remote_device" ? fallbackDevice : fallbackConnector;
  return `${prefix} ${formatShortId(parsed.value, 4, 4)}`;
}

function ActionFilterSelect({
  value,
  availableActions,
}: {
  readonly value: AuditActionFilter;
  readonly availableActions: readonly AuditAction[];
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setAction = useSet(setAuditActionFilter$);
  const label =
    value === "all"
      ? t(($) => {
          return $.auditHistory.filters.allEvents;
        })
      : auditActionFilterLabel(value);

  return (
    <Select
      value={value}
      onValueChange={(nextValue) => {
        if (nextValue === null) {
          return;
        }
        runAuditCommand(
          setAction(parseAuditActionFilter(nextValue), pageSignal),
        );
      }}
    >
      <SelectTrigger
        variant="neutral"
        aria-label={t(($) => {
          return $.auditHistory.filters.allEvents;
        })}
        className={cn(PAGE_TOOLBAR_TRIGGER_CLASS, "w-auto")}
      >
        <SelectValue>{label}</SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        <SelectItem value="all">
          {t(($) => {
            return $.auditHistory.filters.allEvents;
          })}
        </SelectItem>
        {availableActions.map((action) => {
          return (
            <SelectItem key={action} value={action}>
              {auditActionFilterLabel(action)}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

function PrimaryFilterRow({
  filters,
  activeCount,
  loading,
}: {
  readonly filters: AuditFilters;
  readonly activeCount: number;
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setTimeRange = useSet(setAuditTimeRange$);
  const refresh = useSet(refreshAuditPage$);

  const filtersLabel = t(($) => {
    return $.auditHistory.filters.showFilters;
  });
  const refreshLabel = t(($) => {
    return $.auditHistory.filters.refresh;
  });

  return (
    // The workflow and artifact toolbar row: the leading control holds the
    // start of the row, the remaining triggers group at the end. Triggers use
    // the input fill and drop their labels below 520px.
    <div className="flex items-center gap-2">
      <Select
        value={filters.timeRange}
        onValueChange={(value) => {
          if (value !== null && isAuditTimeRange(value)) {
            runAuditCommand(setTimeRange(value, pageSignal));
          }
        }}
      >
        <SelectTrigger
          variant="neutral"
          aria-label={t(($) => {
            return $.auditHistory.filters.anyTime;
          })}
          className={cn(PAGE_TOOLBAR_TRIGGER_CLASS, "w-auto")}
        >
          <CalendarClock size={16} aria-hidden="true" />
          <span className={PAGE_TOOLBAR_LABEL_CLASS}>
            <SelectValue>{auditTimeRangeText(filters.timeRange)}</SelectValue>
          </span>
        </SelectTrigger>
        <SelectContent align="start">
          {AUDIT_TIME_RANGES.map((range) => {
            return (
              <SelectItem key={range} value={range}>
                {auditTimeRangeText(range)}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
      <div className="ml-auto flex shrink-0 items-center gap-2">
        <Collapsible.Trigger
          render={
            <Button
              type="button"
              variant="neutral"
              className={PAGE_TOOLBAR_TRIGGER_CLASS}
              aria-label={filtersLabel}
            />
          }
        >
          <Filter size={16} aria-hidden="true" />
          <span className={PAGE_TOOLBAR_LABEL_CLASS}>{filtersLabel}</span>
          {activeCount > 0 && (
            <span className="flex h-5 min-w-5 items-center justify-center rounded-md bg-nested-fill px-1 text-xs font-medium tabular-nums">
              {activeCount}
            </span>
          )}
        </Collapsible.Trigger>
        {/* An icon-only control is the shared 36px square on the toolbar's
          input fill, not a padded trigger. */}
        <Button
          type="button"
          variant="neutral"
          size="icon"
          showTooltip
          aria-label={refreshLabel}
          disabled={loading}
          onClick={() => {
            runAuditCommand(refresh(pageSignal));
          }}
          className="shrink-0 bg-input"
        >
          <RefreshCw
            size={16}
            className={cn(loading && "animate-spin")}
            aria-hidden="true"
          />
        </Button>
      </div>
    </div>
  );
}

function OutcomeFilterSelect({
  value,
}: {
  readonly value: AuditOutcomeFilter;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setOutcome = useSet(setAuditOutcomeFilter$);
  const label =
    value === "all"
      ? t(($) => {
          return $.auditHistory.filters.allResults;
        })
      : auditOutcomeText(value);

  return (
    <Select
      value={value}
      onValueChange={(nextValue) => {
        if (nextValue === null) {
          return;
        }
        runAuditCommand(
          setOutcome(parseAuditOutcomeFilter(nextValue), pageSignal),
        );
      }}
    >
      <SelectTrigger
        variant="neutral"
        aria-label={t(($) => {
          return $.auditHistory.filters.allResults;
        })}
        className={cn(PAGE_TOOLBAR_TRIGGER_CLASS, "w-auto")}
      >
        <SelectValue>{label}</SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        <SelectItem value="all">
          {t(($) => {
            return $.auditHistory.filters.allResults;
          })}
        </SelectItem>
        <SelectItem value="success">{auditOutcomeText("success")}</SelectItem>
        <SelectItem value="denied">{auditOutcomeText("denied")}</SelectItem>
        <SelectItem value="failure">{auditOutcomeText("failure")}</SelectItem>
      </SelectContent>
    </Select>
  );
}

function ActorFilterSelect({ value }: { readonly value: AuditActorFilter }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const assistantName = useGet(assistantName$);
  const setActor = useSet(setAuditActorFilter$);
  const label =
    value === "all"
      ? t(($) => {
          return $.auditHistory.filters.allActors;
        })
      : auditActorText(value, assistantName);

  return (
    <Select
      value={value}
      onValueChange={(nextValue) => {
        if (nextValue === null) {
          return;
        }
        runAuditCommand(setActor(parseAuditActorFilter(nextValue), pageSignal));
      }}
    >
      <SelectTrigger
        variant="neutral"
        aria-label={t(($) => {
          return $.auditHistory.filters.allActors;
        })}
        className={cn(PAGE_TOOLBAR_TRIGGER_CLASS, "w-auto")}
      >
        <SelectValue>{label}</SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        <SelectItem value="all">
          {t(($) => {
            return $.auditHistory.filters.allActors;
          })}
        </SelectItem>
        <SelectItem value="user">
          {auditActorText("user", assistantName)}
        </SelectItem>
        <SelectItem value="agent">
          {auditActorText("agent", assistantName)}
        </SelectItem>
        <SelectItem value="system">
          {auditActorText("system", assistantName)}
        </SelectItem>
      </SelectContent>
    </Select>
  );
}

function SecondaryFilterRow({
  filters,
  resourceOptions,
}: {
  readonly filters: AuditFilters;
  readonly resourceOptions: readonly AuditResourceOption[];
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setType = useSet(setAuditTypeFilter$);
  const setResource = useSet(setAuditResourceFilter$);
  const allResourcesLabel = t(($) => {
    return $.auditHistory.filters.allResources;
  });
  const selectedResourceLabel = resolveSelectedResourceLabel(
    filters.resourceKey,
    resourceOptions,
    allResourcesLabel,
    t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
    t(($) => {
      return $.auditHistory.fallbacks.remoteDevice;
    }),
  );

  return (
    <div className="flex flex-wrap items-center justify-between gap-2">
      <SegmentControl
        value={filters.type}
        onValueChange={(value) => {
          if (isAuditTypeFilter(value)) {
            runAuditCommand(setType(value, pageSignal));
          }
        }}
        size="sm"
        variant="plain"
        aria-label={t(($) => {
          return $.auditHistory.filters.typeAriaLabel;
        })}
      >
        <SegmentControlItem value="all">
          {t(($) => {
            return $.auditHistory.tabs.all;
          })}
        </SegmentControlItem>
        <SegmentControlItem value="connector">
          {t(($) => {
            return $.auditHistory.tabs.connectors;
          })}
        </SegmentControlItem>
        <SegmentControlItem value="remote_device">
          {t(($) => {
            return $.auditHistory.tabs.remoteDevices;
          })}
        </SegmentControlItem>
      </SegmentControl>

      <div className="flex w-full flex-wrap items-center gap-2 sm:w-auto">
        <ActionFilterSelect
          value={filters.action}
          availableActions={actionsForAuditType(filters.type)}
        />
        <Select
          value={filters.resourceKey}
          onValueChange={(value) => {
            if (value !== null) {
              runAuditCommand(setResource(value, pageSignal));
            }
          }}
        >
          <SelectTrigger
            variant="neutral"
            aria-label={allResourcesLabel}
            className={cn(PAGE_TOOLBAR_TRIGGER_CLASS, "w-auto max-w-52")}
          >
            <SelectValue>{selectedResourceLabel}</SelectValue>
          </SelectTrigger>
          <SelectContent align="end">
            <SelectItem value="all">{allResourcesLabel}</SelectItem>
            {resourceOptions.map((option) => {
              return (
                <SelectItem key={option.key} value={option.key}>
                  {option.deleted
                    ? t(
                        ($) => {
                          return $.auditHistory.filters.deletedResourceOption;
                        },
                        { name: option.label },
                      )
                    : option.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
        <OutcomeFilterSelect value={filters.outcome} />
        <ActorFilterSelect value={filters.actorType} />
      </div>
    </div>
  );
}

export function AuditToolbar({
  filters,
  resourceOptions,
  loading,
}: {
  readonly filters: AuditFilters;
  readonly resourceOptions: readonly AuditResourceOption[];
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const clearThread = useSet(clearAuditThreadFilter$);
  const setRun = useSet(setAuditRunFilter$);
  const activeCount = [
    filters.action,
    filters.type,
    filters.resourceKey,
    filters.outcome,
    filters.actorType,
  ].filter((value) => {
    return value !== "all";
  }).length;

  return (
    <div className="shrink-0 px-4 pt-6 sm:px-6">
      <div className="@container mx-auto flex w-full max-w-[900px] flex-col gap-3">
        <Collapsible.Root>
          <PrimaryFilterRow
            filters={filters}
            activeCount={activeCount}
            loading={loading}
          />
          <Collapsible.Panel className="pt-3">
            <SecondaryFilterRow
              filters={filters}
              resourceOptions={resourceOptions}
            />
          </Collapsible.Panel>
        </Collapsible.Root>
        {(filters.threadId !== null || filters.runId !== null) && (
          <div className="flex flex-wrap items-center gap-2 text-xs">
            {filters.threadId !== null && (
              <Badge className="gap-1.5 text-xs text-foreground">
                <span>
                  {t(
                    ($) => {
                      return $.auditHistory.filters.threadChip;
                    },
                    { id: formatShortId(filters.threadId, 4, 4) },
                  )}
                </span>
                <button
                  type="button"
                  aria-label={t(($) => {
                    return $.auditHistory.filters.clearThreadFilter;
                  })}
                  onClick={() => {
                    runAuditCommand(clearThread(pageSignal));
                  }}
                  className="inline-flex rounded p-0.5 text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground"
                >
                  <X className="size-3" aria-hidden="true" />
                </button>
              </Badge>
            )}
            {filters.runId !== null && (
              <Badge className="gap-1.5 font-mono text-xs text-foreground">
                <span>
                  {t(
                    ($) => {
                      return $.auditHistory.filters.runChip;
                    },
                    { id: formatShortId(filters.runId, 4, 4) },
                  )}
                </span>
                <button
                  type="button"
                  aria-label={t(($) => {
                    return $.auditHistory.filters.clearRunFilter;
                  })}
                  onClick={() => {
                    runAuditCommand(setRun(null, pageSignal));
                  }}
                  className="inline-flex rounded p-0.5 text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground"
                >
                  <X className="size-3" aria-hidden="true" />
                </button>
              </Badge>
            )}
          </div>
        )}
      </div>
    </div>
  );
}
