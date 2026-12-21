import type { AuditAction } from "@okouai/api-contracts/contracts/audit-events";
import {
  Badge,
  Button,
  SegmentControl,
  SegmentControlItem,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  actionsForAuditType,
  AUDIT_TIME_RANGES,
  formatConnectorSlug,
  formatShortId,
  parseAuditActionFilter,
  parseResourceKey,
  type AuditActionFilter,
  type AuditFilters,
  type AuditResourceOption,
  type AuditTimeRange,
  type AuditTypeFilter,
} from "../../signals/audit-page/audit-page-model.ts";
import {
  auditPermissionQuery$,
  setAuditPermissionQuery$,
} from "../../signals/audit-page/audit-permissions.ts";
import {
  setAuditActionFilter$,
  setAuditResourceFilter$,
  setAuditRunFilter$,
  setAuditTimeRange$,
  selectAuditTab$,
  showAuditPermissions$,
} from "../../signals/audit-page/audit-page-signals.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { SearchField } from "../okou-page/search-field.tsx";
import { auditFilterActionLabel, auditTimeRangeText } from "./audit-labels.ts";
import {
  AUDIT_PERMISSION_SEARCH_ID,
  runAuditCommand,
} from "./audit-shared.tsx";

// Every filter shows its value, so the row says what is filtered without a
// count or a second row to open.
const FILTER_TRIGGER_CLASS = "w-auto min-w-0 max-w-56 shrink-0 gap-1.5";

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
  return `${prefix} ${formatShortId(parsed.value, 4)}`;
}

function TimeRangeSelect({ value }: { readonly value: AuditTimeRange }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setTimeRange = useSet(setAuditTimeRange$);
  return (
    <Select
      value={value}
      onValueChange={(nextValue) => {
        if (nextValue !== null && isAuditTimeRange(nextValue)) {
          runAuditCommand(setTimeRange(nextValue, pageSignal));
        }
      }}
    >
      <SelectTrigger
        variant="neutral"
        aria-label={t(($) => {
          return $.auditHistory.filters.timeRangeLabel;
        })}
        className={FILTER_TRIGGER_CLASS}
      >
        <SelectValue className="min-w-0 truncate">
          {auditTimeRangeText(value)}
        </SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        {AUDIT_TIME_RANGES.map((range) => {
          return (
            <SelectItem key={range} value={range}>
              {auditTimeRangeText(range)}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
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
  const allLabel = t(($) => {
    return $.auditHistory.filters.allEvents;
  });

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
          return $.auditHistory.filters.eventLabel;
        })}
        className={FILTER_TRIGGER_CLASS}
      >
        <SelectValue className="min-w-0 truncate">
          {value === "all" ? allLabel : auditFilterActionLabel(value)}
        </SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        <SelectItem value="all">{allLabel}</SelectItem>
        {availableActions.map((action) => {
          return (
            <SelectItem key={action} value={action}>
              {auditFilterActionLabel(action)}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

function ResourceFilterSelect({
  value,
  options,
}: {
  readonly value: string;
  readonly options: readonly AuditResourceOption[];
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const setResource = useSet(setAuditResourceFilter$);
  const allLabel = t(($) => {
    return $.auditHistory.filters.allResources;
  });
  const selectedLabel = resolveSelectedResourceLabel(
    value,
    options,
    allLabel,
    t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
    t(($) => {
      return $.auditHistory.fallbacks.remoteDevice;
    }),
  );

  return (
    <Select
      value={value}
      onValueChange={(nextValue) => {
        if (nextValue !== null) {
          runAuditCommand(setResource(nextValue, pageSignal));
        }
      }}
    >
      <SelectTrigger
        variant="neutral"
        aria-label={t(($) => {
          return $.auditHistory.filters.resourceLabel;
        })}
        className={FILTER_TRIGGER_CLASS}
      >
        <SelectValue className="min-w-0 truncate">{selectedLabel}</SelectValue>
      </SelectTrigger>
      <SelectContent align="end">
        <SelectItem value="all">{allLabel}</SelectItem>
        {options.map((option) => {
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
  );
}

function ScopedFilterChip({
  label,
  clearLabel,
  onClear,
}: {
  readonly label: string;
  readonly clearLabel: string;
  readonly onClear: () => void;
}) {
  return (
    <Badge className="h-7 gap-1 py-0 pl-2 pr-0.5 text-xs text-foreground">
      <span className="font-mono">{label}</span>
      <Button
        type="button"
        variant="quiet"
        size="icon-2xs"
        aria-label={clearLabel}
        onClick={onClear}
      >
        <X aria-hidden="true" />
      </Button>
    </Badge>
  );
}

// Current permissions has no activity filters, so its search takes their place
// at the end of the row, and a line of its own once the row runs short. It
// rolls out behind its own switch; without the field the query stays empty.
function PermissionSearch() {
  const { t } = useTranslation();
  const enabled =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.AuditPermissionSearch
    ] === true;
  const query = useGet(auditPermissionQuery$);
  const setQuery = useSet(setAuditPermissionQuery$);
  if (!enabled) {
    return null;
  }
  return (
    <SearchField
      id={AUDIT_PERMISSION_SEARCH_ID}
      label={t(($) => {
        return $.auditHistory.current.search;
      })}
      value={query}
      onChange={setQuery}
      className="w-full @3xl:ml-auto @3xl:w-56"
    />
  );
}

function AuditSegment({
  value,
  label,
  compact,
}: {
  readonly value: AuditTypeFilter | "permissions";
  readonly label: string;
  readonly compact: string;
}) {
  return (
    <SegmentControlItem value={value} aria-label={label}>
      <span className="@max-xl:hidden">{label}</span>
      <span className="@xl:hidden">{compact}</span>
    </SegmentControlItem>
  );
}

export function AuditToolbar({
  permissionsEnabled,
  filters,
  resourceOptions,
}: {
  readonly permissionsEnabled: boolean;
  readonly filters: AuditFilters;
  readonly resourceOptions: readonly AuditResourceOption[];
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const selectTab = useSet(selectAuditTab$);
  const permissions = useGet(showAuditPermissions$) && permissionsEnabled;
  const setRun = useSet(setAuditRunFilter$);

  return (
    <div className="@container flex flex-col gap-3">
      {/* Keep the track intact. Long translations scroll independently of the filters. */}
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex min-w-0 overflow-x-auto [scrollbar-width:none] @max-xl:w-full">
          <SegmentControl
            value={permissions ? "permissions" : filters.type}
            onValueChange={(value) => {
              if (value === "permissions" || isAuditTypeFilter(value)) {
                runAuditCommand(selectTab(value, pageSignal));
              }
            }}
            aria-label={t(($) => {
              return $.auditHistory.filters.typeAriaLabel;
            })}
            className="w-max @max-xl:min-w-full @max-xl:[&_[role=radio]]:grow @max-xl:[&_[role=radio]]:px-1.5 @max-xl:[&_[role=radio]]:text-xs @max-xs:[&_[role=radio]]:px-1"
          >
            <AuditSegment
              value="all"
              label={t(($) => {
                return $.auditHistory.tabs.all;
              })}
              compact={t(($) => {
                return $.auditHistory.compactTabs.all;
              })}
            />
            <SegmentControlItem value="connector">
              {t(($) => {
                return $.auditHistory.tabs.connectors;
              })}
            </SegmentControlItem>
            <AuditSegment
              value="remote_device"
              label={t(($) => {
                return $.auditHistory.tabs.remoteDevices;
              })}
              compact={t(($) => {
                return $.auditHistory.compactTabs.devices;
              })}
            />
            {permissionsEnabled && (
              <AuditSegment
                value="permissions"
                label={t(($) => {
                  return $.auditHistory.tabs.permissions;
                })}
                compact={t(($) => {
                  return $.auditHistory.detail.permissions;
                })}
              />
            )}
          </SegmentControl>
        </div>
        {permissions ? (
          <PermissionSearch />
        ) : (
          <div className="flex min-w-0 flex-wrap items-center gap-2 @max-md:-mx-4 @max-md:w-[calc(100%+2rem)] @max-md:flex-nowrap @max-md:overflow-x-auto @max-md:px-4 @max-md:[scrollbar-width:none] @3xl:ml-auto">
            <TimeRangeSelect value={filters.timeRange} />
            <ActionFilterSelect
              value={filters.action}
              availableActions={actionsForAuditType(filters.type)}
            />
            <ResourceFilterSelect
              value={filters.resourceKey}
              options={resourceOptions}
            />
          </div>
        )}
      </div>
      {!permissions && filters.runId !== null && (
        <div className="flex flex-wrap items-center gap-2">
          <ScopedFilterChip
            label={t(
              ($) => {
                return $.auditHistory.filters.runChip;
              },
              { id: formatShortId(filters.runId, 4) },
            )}
            clearLabel={t(($) => {
              return $.auditHistory.filters.clearRunFilter;
            })}
            onClear={() => {
              runAuditCommand(setRun(null, pageSignal));
            }}
          />
        </div>
      )}
    </div>
  );
}
