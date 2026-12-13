import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { surfaceVariants } from "@okouai/ui";
import { ArrowUpRight, Bot, MessageCircle, UserRound } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import {
  buildAuditJourneyGroups,
  formatShortId,
  type AuditJourneyGroup,
} from "../../signals/audit-page/audit-page-model.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { nowDate } from "../../lib/time.ts";
import { Link } from "../router/link.tsx";
import { auditJourneyScopeText } from "./audit-labels.ts";
import { AuditEventRow } from "./audit-event-row.tsx";

function useJourneyHeading(group: AuditJourneyGroup): string {
  const { t } = useTranslation();
  switch (group.kind) {
    case "thread": {
      return (
        group.threadTitle ??
        t(
          ($) => {
            return $.auditHistory.fallbacks.conversation;
          },
          { id: formatShortId(group.threadId, 4, 4) },
        )
      );
    }
    case "run": {
      return t(
        ($) => {
          return $.auditHistory.journey.backgroundRun;
        },
        { id: formatShortId(group.runId, 4, 4) },
      );
    }
    case "user_changes": {
      return t(($) => {
        return $.auditHistory.journey.otherChanges;
      });
    }
    case "system_activity": {
      return t(($) => {
        return $.auditHistory.journey.otherChanges;
      });
    }
  }
}

function formatJourneyWindow(
  earliestIso: string,
  latestIso: string,
  formatters: AuditFormatters,
): string {
  const earliest = new Date(earliestIso);
  const latest = new Date(latestIso);
  const todayKey = formatters.dayKey.format(nowDate());
  const startDay = formatters.dayKey.format(earliest);
  const endDay = formatters.dayKey.format(latest);
  const startClock = formatters.shortTime.format(earliest);
  const endClock = formatters.shortTime.format(latest);

  if (startDay === endDay) {
    const span =
      startClock === endClock ? startClock : `${startClock}–${endClock}`;
    return startDay === todayKey
      ? span
      : `${formatters.shortMonthDay.format(earliest)} · ${span}`;
  }
  return `${formatters.shortMonthDay.format(earliest)} ${startClock}–${formatters.shortMonthDay.format(latest)} ${endClock}`;
}

function JourneyCard({
  group,
  formatters,
  selectedEventId,
  onSelectEvent,
}: {
  readonly group: AuditJourneyGroup;
  readonly formatters: AuditFormatters;
  readonly selectedEventId: string | null;
  readonly onSelectEvent: (eventId: string, trigger: HTMLElement) => void;
}) {
  const { t } = useTranslation();
  const heading = useJourneyHeading(group);
  return (
    <article className={surfaceVariants({ className: "overflow-hidden" })}>
      <header className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 px-4 py-3">
        {group.kind === "thread" ? (
          <Link
            pathname={ROUTES.chat}
            options={{ pathParams: { threadId: group.threadId } }}
            className="inline-flex min-w-0 max-w-full items-center gap-2 text-xs font-medium text-foreground no-underline hover:underline"
          >
            <MessageCircle
              className="size-4 shrink-0 text-muted-foreground"
              aria-hidden="true"
            />
            <span className="truncate">{heading}</span>
            <ArrowUpRight
              className="size-3 shrink-0 text-muted-foreground"
              aria-hidden="true"
            />
          </Link>
        ) : (
          <h2 className="flex min-w-0 items-center gap-2 text-xs font-medium text-foreground">
            {group.kind === "run" ? (
              <Bot
                className="size-4 shrink-0 text-muted-foreground"
                aria-hidden="true"
              />
            ) : (
              <UserRound
                className="size-4 shrink-0 text-muted-foreground"
                aria-hidden="true"
              />
            )}
            <span className="truncate">{heading}</span>
          </h2>
        )}
        <span
          title={auditJourneyScopeText(group.scopeKind)}
          className="text-[11px] text-muted-foreground"
        >
          {t(
            ($) => {
              return $.auditHistory.journey.recordsOnPage;
            },
            { count: group.steps.length },
          )}
        </span>
        <p className="w-full text-[11px] tabular-nums text-muted-foreground">
          {t(
            ($) => {
              return $.auditHistory.dates.dayWithZone;
            },
            {
              day: formatJourneyWindow(
                group.earliestOccurredAt,
                group.latestOccurredAt,
                formatters,
              ),
              zone: formatters.zoneLabel,
            },
          )}
        </p>
      </header>
      {group.steps.map((event) => {
        return (
          <AuditEventRow
            key={event.id}
            event={event}
            formatters={formatters}
            selected={selectedEventId === event.id}
            onSelect={onSelectEvent}
          />
        );
      })}
    </article>
  );
}

export function AuditJourneyView({
  events,
  formatters,
  selectedEventId,
  onSelectEvent,
}: {
  readonly events: readonly AuditEvent[];
  readonly formatters: AuditFormatters;
  readonly selectedEventId: string | null;
  readonly onSelectEvent: (eventId: string, trigger: HTMLElement) => void;
}) {
  const groups = buildAuditJourneyGroups(events);
  return (
    <div data-audit-layout="journey" className="flex flex-col gap-3">
      {groups.map((group) => {
        return (
          <JourneyCard
            key={group.key}
            group={group}
            formatters={formatters}
            selectedEventId={selectedEventId}
            onSelectEvent={onSelectEvent}
          />
        );
      })}
    </div>
  );
}
