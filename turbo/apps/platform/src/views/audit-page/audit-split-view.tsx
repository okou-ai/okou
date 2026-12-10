import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { cn, surfaceVariants } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { nowDate } from "../../lib/time.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import {
  groupEventsByDay,
  type AuditPageSize,
} from "../../signals/audit-page/audit-page-model.ts";
import { AuditEventRow } from "./audit-event-row.tsx";
import { AuditEventDetailPanel } from "./audit-event-detail.tsx";
import { formatAuditDayHeading } from "./audit-labels.ts";
import { AuditPaginationFooter } from "./audit-shared.tsx";

export function AuditSplitView({
  events,
  formatters,
  inlineSelectedEvent,
  activeRowId,
  pageIndex,
  limit,
  hasNext,
  loading,
  onSelectEvent,
  onCloseDetail,
  onFilterByRun,
  onPrevious,
  onNext,
  onPageSizeChange,
}: {
  readonly events: readonly AuditEvent[];
  readonly formatters: AuditFormatters;
  readonly inlineSelectedEvent: AuditEvent | null;
  readonly activeRowId: string | null;
  readonly pageIndex: number;
  readonly limit: AuditPageSize;
  readonly hasNext: boolean;
  readonly loading: boolean;
  readonly onSelectEvent: (eventId: string) => void;
  readonly onCloseDetail: () => void;
  readonly onFilterByRun: (runId: string) => void;
  readonly onPrevious: () => void;
  readonly onNext: () => void;
  readonly onPageSizeChange: (size: AuditPageSize) => void;
}) {
  const { t } = useTranslation();
  const current = nowDate();
  const sections = groupEventsByDay(events, (date) => {
    return formatters.dayKey.format(date);
  });

  return (
    <div
      data-audit-layout="split"
      className={surfaceVariants({
        className: cn(
          "grid min-h-[420px] overflow-clip",
          inlineSelectedEvent !== null
            ? "grid-cols-1 lg:grid-cols-[minmax(0,1fr)_320px]"
            : "grid-cols-1",
        ),
      })}
    >
      <div className="flex min-w-0 flex-col">
        <div className="flex-1">
          {sections.map((section, index) => {
            const heading = formatAuditDayHeading(
              section.sampleDate,
              current,
              formatters,
            );
            return (
              <div key={section.dayKey}>
                <p
                  className={cn(
                    "px-4 pb-2.5 text-xs text-muted-foreground",
                    index === 0 ? "pt-4" : "border-t border-divider/50 pt-4",
                  )}
                >
                  {index === 0
                    ? t(
                        ($) => {
                          return $.auditHistory.dates.dayWithZone;
                        },
                        { day: heading, zone: formatters.zoneLabel },
                      )
                    : heading}
                </p>
                {section.events.map((event) => {
                  return (
                    <AuditEventRow
                      key={event.id}
                      event={event}
                      formatters={formatters}
                      selected={activeRowId === event.id}
                      onSelect={onSelectEvent}
                    />
                  );
                })}
              </div>
            );
          })}
        </div>
        <div className="mt-auto">
          <AuditPaginationFooter
            pageIndex={pageIndex}
            limit={limit}
            count={events.length}
            hasNext={hasNext}
            loading={loading}
            compact
            onPrevious={onPrevious}
            onNext={onNext}
            onPageSizeChange={onPageSizeChange}
          />
        </div>
      </div>
      {inlineSelectedEvent !== null && (
        <div className="hidden lg:block">
          <div className="h-full">
            <AuditEventDetailPanel
              event={inlineSelectedEvent}
              formatters={formatters}
              onClose={onCloseDetail}
              onFilterByRun={onFilterByRun}
            />
          </div>
        </div>
      )}
    </div>
  );
}
