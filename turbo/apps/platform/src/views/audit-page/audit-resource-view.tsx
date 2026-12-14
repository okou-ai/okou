import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { surfaceVariants } from "@okouai/ui";
import { nowDate } from "../../lib/time.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { groupEventsByDay } from "../../signals/audit-page/audit-page-model.ts";
import { AuditEventRow } from "./audit-event-row.tsx";
import { formatAuditDayHeading } from "./audit-labels.ts";

export function AuditResourceView({
  events,
  formatters,
  activeRowId,
  onSelectEvent,
}: {
  readonly events: readonly AuditEvent[];
  readonly formatters: AuditFormatters;
  readonly activeRowId: string | null;
  readonly onSelectEvent: (eventId: string, trigger: HTMLElement) => void;
}) {
  const current = nowDate();
  const sections = groupEventsByDay(events, (date) => {
    return formatters.dayKey.format(date);
  });

  return (
    <div data-audit-layout="resource" className="flex flex-col gap-6">
      {sections.map((section) => {
        return (
          <section key={section.dayKey}>
            {/* The artifact library's day heading and the workflow list's
              inset rows, divided by hairlines that stop short of the edge. */}
            <h2 className="mb-3 text-sm font-medium text-muted-foreground">
              {formatAuditDayHeading(section.sampleDate, current, formatters)}
            </h2>
            <div
              className={surfaceVariants({ className: "overflow-hidden p-2" })}
            >
              {section.events.map((event, index) => {
                return (
                  <div key={event.id}>
                    {index > 0 ? (
                      <div className="mx-3 h-px bg-divider/50" />
                    ) : null}
                    <AuditEventRow
                      event={event}
                      formatters={formatters}
                      selected={activeRowId === event.id}
                      onSelect={onSelectEvent}
                    />
                  </div>
                );
              })}
            </div>
          </section>
        );
      })}
    </div>
  );
}
