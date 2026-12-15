import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { cn, surfaceVariants } from "@okouai/ui";
import { nowDate } from "../../lib/time.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { groupEventsByDay } from "../../signals/audit-page/audit-page-model.ts";
import { AuditEventRow } from "./audit-event-row.tsx";
import { formatAuditDayHeading } from "./audit-labels.ts";

export function AuditResourceView({
  fadeBelow,
  events,
  formatters,
  activeRowId,
  onSelectEvent,
}: {
  readonly fadeBelow: boolean;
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
              {fadeBelow && section === sections.at(-1) && (
                <div
                  aria-hidden="true"
                  className="mask-b-from-0% mask-b-to-100%"
                >
                  {["w-2/5", "w-1/4"].map((width) => {
                    return (
                      <div
                        key={width}
                        className="flex items-center gap-3 border-t border-divider/40 px-4 py-3"
                      >
                        <div className="size-6 rounded-md bg-muted-foreground/20" />
                        <div
                          className={cn(
                            "h-2.5 rounded-full bg-muted-foreground/20",
                            width,
                          )}
                        />
                        <div className="ml-auto h-2 w-16 rounded-full bg-muted-foreground/20" />
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          </section>
        );
      })}
    </div>
  );
}
