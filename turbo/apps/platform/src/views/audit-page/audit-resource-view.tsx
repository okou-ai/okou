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
    <div data-audit-layout="resource" className="flex flex-col gap-5">
      {sections.map((section) => {
        return (
          <section key={section.dayKey}>
            <h2 className="mb-2 text-sm font-medium">
              {formatAuditDayHeading(section.sampleDate, current, formatters)}
            </h2>
            <div className={surfaceVariants({ className: "overflow-hidden" })}>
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
          </section>
        );
      })}
    </div>
  );
}
