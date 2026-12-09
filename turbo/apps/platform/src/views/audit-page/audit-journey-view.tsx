import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { Badge, cn, surfaceVariants } from "@okouai/ui";
import { ArrowUpRight, Bot, ChevronRight, MessageCircle } from "lucide-react";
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
import { auditEventHeading, auditJourneyScopeText } from "./audit-labels.ts";
import {
  AuditActor,
  AuditOutcome,
  useAuditResourceLine,
} from "./audit-shared.tsx";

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
          { id: formatShortId(group.threadId ?? group.key, 4, 4) },
        )
      );
    }
    case "run": {
      return t(
        ($) => {
          return $.auditHistory.journey.backgroundRun;
        },
        { id: formatShortId(group.runIds[0] ?? group.key, 4, 4) },
      );
    }
    case "user_changes": {
      return t(($) => {
        return $.auditHistory.journey.changesYouMade;
      });
    }
    case "system_activity": {
      return t(($) => {
        return $.auditHistory.journey.systemActivity;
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

function JourneyStepButton({
  event,
  formatters,
  showRunTag,
  selected,
  onSelect,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly showRunTag: boolean;
  readonly selected: boolean;
  readonly onSelect: (eventId: string) => void;
}) {
  const { t } = useTranslation();
  const heading = auditEventHeading(event);
  const resource = useAuditResourceLine(event);
  const subtitle =
    showRunTag && event.runId
      ? t(
          ($) => {
            return $.auditHistory.journey.stepResourceWithRun;
          },
          { resource: resource.line, runId: formatShortId(event.runId, 4, 4) },
        )
      : resource.line;

  return (
    <button
      type="button"
      onClick={() => {
        onSelect(event.id);
      }}
      aria-label={t(
        ($) => {
          return $.auditHistory.inspectEventAriaLabel;
        },
        { event: heading, resource: resource.primary },
      )}
      className={cn(
        "relative mb-1.5 flex w-full flex-col items-start gap-1 rounded-lg px-2.5 py-2.5 text-left transition-colors last:mb-0 focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-ring sm:flex-row sm:items-center sm:gap-4",
        selected ? "bg-state-selected" : "hover:bg-state-hover",
      )}
    >
      <span
        aria-hidden="true"
        className="absolute -left-6 top-4 size-2 rounded-full border border-border bg-card sm:top-1/2 sm:-translate-y-1/2"
      />
      <span className="flex w-full items-center justify-between gap-2 sm:contents">
        <span className="shrink-0 font-mono text-xs tabular-nums text-muted-foreground sm:w-16">
          {formatters.timeWithSeconds.format(new Date(event.occurredAt))}
        </span>
        <span className="sm:order-3">
          <AuditOutcome outcome={event.outcome} />
        </span>
      </span>
      <span className="min-w-0 w-full sm:order-2 sm:w-auto sm:flex-1">
        <span className="block truncate text-[13px] font-medium text-foreground">
          {heading}
        </span>
        <span className="mt-0.5 block truncate text-xs text-muted-foreground">
          {subtitle}
        </span>
      </span>
    </button>
  );
}

function MultiStepJourneyCard({
  group,
  formatters,
  selectedEventId,
  onSelectEvent,
}: {
  readonly group: AuditJourneyGroup;
  readonly formatters: AuditFormatters;
  readonly selectedEventId: string | null;
  readonly onSelectEvent: (eventId: string) => void;
}) {
  const { t } = useTranslation();
  const heading = useJourneyHeading(group);
  const timeWindow = formatJourneyWindow(
    group.earliestOccurredAt,
    group.latestOccurredAt,
    formatters,
  );
  const metaParts: string[] = [];
  if (group.kind === "thread" && group.runIds.length === 1 && group.runIds[0]) {
    metaParts.push(
      t(
        ($) => {
          return $.auditHistory.journey.singleRunMeta;
        },
        { id: formatShortId(group.runIds[0], 4, 4) },
      ),
    );
  } else if (group.kind === "thread" && group.runIds.length > 1) {
    metaParts.push(
      t(
        ($) => {
          return $.auditHistory.journey.multipleRunsMeta;
        },
        { count: group.runIds.length },
      ),
    );
  }
  metaParts.push(timeWindow);

  const isStandalone =
    group.kind === "user_changes" || group.kind === "system_activity";

  return (
    <article
      className={surfaceVariants({ className: "overflow-hidden px-5 py-5" })}
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          {group.kind === "thread" && group.threadId ? (
            <Link
              pathname={ROUTES.chat}
              options={{ pathParams: { threadId: group.threadId } }}
              className="inline-flex max-w-full items-center gap-2 text-sm font-medium text-foreground no-underline hover:underline"
            >
              <MessageCircle
                className="size-4 shrink-0 text-muted-foreground"
                aria-hidden="true"
              />
              <span className="truncate">{heading}</span>
              <ArrowUpRight
                className="size-3.5 shrink-0 text-muted-foreground"
                aria-hidden="true"
              />
            </Link>
          ) : (
            <h2 className="flex items-center gap-2 truncate text-sm font-medium text-foreground">
              {group.kind === "run" && (
                <Bot
                  className="size-4 shrink-0 text-muted-foreground"
                  aria-hidden="true"
                />
              )}
              <span className="truncate">{heading}</span>
            </h2>
          )}
          <p className="mt-1.5 text-xs tabular-nums text-muted-foreground">
            {metaParts.join(" · ")}
          </p>
        </div>
        {isStandalone ? (
          <AuditActor
            actorType={group.kind === "user_changes" ? "user" : "system"}
          />
        ) : (
          <Badge className="text-xs font-medium text-foreground">
            {auditJourneyScopeText(group.scopeKind)}
          </Badge>
        )}
      </div>

      <div className="ml-2 mt-5 border-l border-divider pl-5">
        {group.steps.map((step) => {
          return (
            <JourneyStepButton
              key={step.id}
              event={step}
              formatters={formatters}
              showRunTag={group.runIds.length > 1}
              selected={selectedEventId === step.id}
              onSelect={onSelectEvent}
            />
          );
        })}
      </div>
    </article>
  );
}

function SingleStepJourneyCard({
  group,
  event,
  formatters,
  selected,
  onSelectEvent,
}: {
  readonly group: AuditJourneyGroup;
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly selected: boolean;
  readonly onSelectEvent: (eventId: string) => void;
}) {
  const { t } = useTranslation();
  const heading = useJourneyHeading(group);
  const eventTitle = auditEventHeading(event);
  const resource = useAuditResourceLine(event);
  const clock = formatters.timeWithSeconds.format(new Date(event.occurredAt));
  const todayKey = formatters.dayKey.format(nowDate());
  const eventDay = formatters.dayKey.format(new Date(event.occurredAt));
  const timeText =
    eventDay === todayKey
      ? clock
      : `${formatters.shortMonthDay.format(new Date(event.occurredAt))} ${clock}`;
  const isStandalone =
    group.kind === "user_changes" || group.kind === "system_activity";
  const detailHint =
    event.details.permission ?? event.details.operation ?? eventTitle;
  const summaryParts = isStandalone
    ? [eventTitle, resource.line, timeText]
    : [resource.primary, detailHint, timeText];
  const inspectLabel = t(
    ($) => {
      return $.auditHistory.inspectEventAriaLabel;
    },
    { event: eventTitle, resource: resource.primary },
  );

  return (
    <article
      className={surfaceVariants({
        className: cn(
          "flex items-center justify-between gap-3 px-5 py-4 transition-colors",
          selected && "bg-state-selected",
        ),
      })}
    >
      <div className="min-w-0 flex-1">
        {group.kind === "thread" && group.threadId ? (
          <Link
            pathname={ROUTES.chat}
            options={{ pathParams: { threadId: group.threadId } }}
            className="inline-flex max-w-full items-center gap-2 text-sm font-medium text-foreground no-underline hover:underline"
          >
            <MessageCircle
              className="size-4 shrink-0 text-muted-foreground"
              aria-hidden="true"
            />
            <span className="truncate">{heading}</span>
            <ArrowUpRight
              className="size-3.5 shrink-0 text-muted-foreground"
              aria-hidden="true"
            />
          </Link>
        ) : (
          <h2 className="truncate text-sm font-medium text-foreground">
            {heading}
          </h2>
        )}
        <button
          type="button"
          onClick={() => {
            onSelectEvent(event.id);
          }}
          className="mt-1 block max-w-full truncate rounded text-left text-xs tabular-nums text-muted-foreground transition-colors hover:text-foreground focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-ring"
        >
          {summaryParts.join(" · ")}
        </button>
      </div>
      <button
        type="button"
        onClick={() => {
          onSelectEvent(event.id);
        }}
        aria-label={inspectLabel}
        className="inline-flex shrink-0 items-center gap-2 rounded-lg px-2 py-1.5 transition-colors hover:bg-state-hover focus-visible:outline-hidden focus-visible:ring-2 focus-visible:ring-ring"
      >
        {isStandalone ? (
          <AuditActor actorType={event.actorType} />
        ) : (
          <AuditOutcome outcome={event.outcome} />
        )}
        <ChevronRight
          className="size-3.5 text-muted-foreground"
          aria-hidden="true"
        />
      </button>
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
  readonly onSelectEvent: (eventId: string) => void;
}) {
  const groups = buildAuditJourneyGroups(events);

  return (
    <div data-audit-layout="journey" className="flex flex-col gap-4">
      {groups.map((group) => {
        const singleEvent = group.steps.length === 1 ? group.steps[0] : null;
        if (singleEvent) {
          return (
            <SingleStepJourneyCard
              key={group.key}
              group={group}
              event={singleEvent}
              formatters={formatters}
              selected={selectedEventId === singleEvent.id}
              onSelectEvent={onSelectEvent}
            />
          );
        }
        return (
          <MultiStepJourneyCard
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
