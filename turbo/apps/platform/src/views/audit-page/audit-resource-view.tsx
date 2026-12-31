import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { cn, surfaceVariants } from "@okouai/ui";
import { nowDate } from "../../lib/time.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { groupEventsByDay } from "../../signals/audit-page/audit-page-model.ts";
import { SettingsGroupHeading } from "../okou-page/components/settings/settings-list.tsx";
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
    <div data-audit-layout="resource" className="flex flex-col gap-8">
      {sections.map((section) => {
        return (
          <section key={section.dayKey} className="flex flex-col gap-3">
            {/* A day reads as any other settings group. Its rows are inset and
              divided by hairlines that stop short of the edge. Each row draws
              its own hairline, so an open row can hide the two that touch it. */}
            <SettingsGroupHeading
              title={formatAuditDayHeading(
                section.sampleDate,
                current,
                formatters,
              )}
            />
            <div
              className={surfaceVariants({
                className: "overflow-hidden p-2",
              })}
            >
              {section.events.map((event) => {
                return (
                  <AuditEventRow
                    key={event.id}
                    event={event}
                    formatters={formatters}
                    onFilterByRun={onFilterByRun}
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
                        className="flex items-center gap-3 mx-3 border-t border-divider/50 py-3"
                      >
                        <div className="size-8 rounded-lg bg-muted-foreground/20" />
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
