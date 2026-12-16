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
  onFilterByRun,
}: {
  readonly fadeBelow: boolean;
  readonly events: readonly AuditEvent[];
  readonly formatters: AuditFormatters;
  readonly onFilterByRun: (runId: string) => void;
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
            <h3 className="mb-3 text-sm font-medium text-muted-foreground">
              {formatAuditDayHeading(section.sampleDate, current, formatters)}
            </h3>
            <div
              className={surfaceVariants({
                className: "overflow-hidden p-2 max-sm:p-1",
              })}
            >
              {section.events.map((event, index) => {
                return (
                  <div key={event.id}>
                    {index > 0 ? (
                      <div className="mx-3 h-px bg-divider/50 max-sm:mx-2.5" />
                    ) : null}
                    <AuditEventRow
                      event={event}
                      formatters={formatters}
                      onFilterByRun={onFilterByRun}
                    />
                  </div>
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
