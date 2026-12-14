import { Clock, Repeat, Wrench, Bot, Terminal } from "lucide-react";
import { Markdown } from "../../../components/markdown.tsx";
import { Popover, PopoverContent, PopoverTrigger } from "@okouai/ui";
import {
  formatActivityDurationMs,
  formatActivityEventTime,
  type ActivityDurationFormats,
} from "../../../../signals/activity-page/activity-time.ts";
import { toStringList } from "../../../../signals/activity-page/log-detail-utils.ts";
import { isNonArrayRecord } from "../../../../signals/utils.ts";
import { useTranslation } from "react-i18next";
import { useGet } from "ccstate-react";
import {
  integerFormat$,
  numberFormat$,
  oneDecimalFormat$,
} from "../../../../signals/locale-formatters.ts";

// Exported for reuse
export function formatEventTime(
  isoString: string,
  clockTimeFormat: Intl.DateTimeFormat,
  clockSecondsFormat: Intl.NumberFormat,
  startedAt?: string | null,
): string {
  return formatActivityEventTime(
    isoString,
    clockTimeFormat,
    clockSecondsFormat,
    startedAt,
  );
}

// Exported for reuse
export function formatDuration(
  ms: number,
  formats: ActivityDurationFormats,
): string {
  return formatActivityDurationMs(ms, formats);
}

// ============ SYSTEM EVENT (Init) ============

function CategoryPopover({
  icon: Icon,
  label,
  count,
  items,
}: {
  icon: typeof Wrench;
  label: string;
  count: number;
  items: string[];
}) {
  const numberFormat = useGet(numberFormat$);
  const itemKeyCounts = new Map<string, number>();

  return (
    <Popover>
      <PopoverTrigger className="inline-flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground transition-colors">
        <Icon className="h-3 w-3" />
        <span>
          {numberFormat.format(count)} {label}
        </span>
      </PopoverTrigger>
      <PopoverContent
        align="start"
        className="w-80 max-h-64 overflow-y-auto p-3"
      >
        <div className="flex flex-wrap gap-1.5">
          {items.map((item) => {
            const occurrence = itemKeyCounts.get(item) ?? 0;
            itemKeyCounts.set(item, occurrence + 1);
            return (
              <span
                key={occurrence === 0 ? item : `${item}:${occurrence}`}
                className="text-xs text-muted-foreground"
              >
                {item}
              </span>
            );
          })}
        </div>
      </PopoverContent>
    </Popover>
  );
}

function toNonNegativeFiniteNumber(value: unknown): number | null {
  return typeof value === "number" && Number.isFinite(value) && value >= 0
    ? value
    : null;
}

function toNonNegativeInteger(value: unknown): number | null {
  return typeof value === "number" &&
    Number.isFinite(value) &&
    value >= 0 &&
    Number.isInteger(value)
    ? value
    : null;
}

export function SystemInitContent({
  eventData: data,
}: {
  eventData: Record<string, unknown>;
}) {
  const { t } = useTranslation();
  const tools = toStringList(data.tools);
  const agents = toStringList(data.agents);
  const slashCommands = toStringList(data.slash_commands);

  const hasAnyItems =
    tools.length > 0 || agents.length > 0 || slashCommands.length > 0;

  if (!hasAnyItems) {
    return null;
  }

  return (
    <div className="flex flex-wrap gap-2">
      {tools.length > 0 && (
        <CategoryPopover
          icon={Wrench}
          label={t(
            ($) => {
              return $.activity.events.tools;
            },
            { count: tools.length },
          )}
          count={tools.length}
          items={tools}
        />
      )}
      {agents.length > 0 && (
        <CategoryPopover
          icon={Bot}
          label={t(
            ($) => {
              return $.activity.events.agents;
            },
            { count: agents.length },
          )}
          count={agents.length}
          items={agents}
        />
      )}
      {slashCommands.length > 0 && (
        <CategoryPopover
          icon={Terminal}
          label={t(
            ($) => {
              return $.activity.events.commands;
            },
            { count: slashCommands.length },
          )}
          count={slashCommands.length}
          items={slashCommands.map((cmd) => {
            return `/${cmd}`;
          })}
        />
      )}
    </div>
  );
}

// ============ RESULT EVENT (Final stats) ============

function ModelUsagePopover({
  modelUsage,
}: {
  modelUsage: Record<string, unknown>;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const entries = Object.entries(modelUsage).flatMap(([model, usage]) => {
    if (!isNonArrayRecord(usage)) {
      return [];
    }
    const inputTokens = toNonNegativeInteger(usage.inputTokens);
    const outputTokens = toNonNegativeInteger(usage.outputTokens);
    return inputTokens || outputTokens
      ? [{ model, inputTokens, outputTokens }]
      : [];
  });
  if (entries.length === 0) {
    return null;
  }

  return (
    <Popover>
      <PopoverTrigger className="inline-flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground transition-colors">
        <Wrench className="h-3 w-3" />
        <span>
          {t(
            ($) => {
              return $.activity.events.models;
            },
            {
              count: entries.length,
              formattedCount: numberFormat.format(entries.length),
            },
          )}
        </span>
      </PopoverTrigger>
      <PopoverContent
        align="start"
        className="w-80 max-h-64 overflow-y-auto p-3"
      >
        <div className="space-y-1.5">
          {entries.map(({ model, inputTokens, outputTokens }) => {
            return (
              <div key={model} className="text-xs font-mono">
                <div className="text-foreground font-medium">{model}</div>
                <div className="text-muted-foreground pl-2">
                  {inputTokens && (
                    <div>
                      {t(
                        ($) => {
                          return $.activity.events.inputTokens;
                        },
                        {
                          formattedCount: numberFormat.format(inputTokens),
                        },
                      )}
                    </div>
                  )}
                  {outputTokens && (
                    <div>
                      {t(
                        ($) => {
                          return $.activity.events.outputTokens;
                        },
                        {
                          formattedCount: numberFormat.format(outputTokens),
                        },
                      )}
                    </div>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      </PopoverContent>
    </Popover>
  );
}

// Exported for use in EventGroupCard
export function ResultEventContent({
  eventData: data,
}: {
  eventData: Record<string, unknown>;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const integerFormat = useGet(integerFormat$);
  const oneDecimalFormat = useGet(oneDecimalFormat$);
  const durationMs = toNonNegativeFiniteNumber(data.duration_ms);
  const numTurns = toNonNegativeInteger(data.num_turns);
  const result = typeof data.result === "string" ? data.result : null;

  return (
    <div className="space-y-2">
      {/* Summary stats - horizontal layout like SystemInitContent */}
      <div className="flex flex-wrap gap-2">
        {durationMs !== null && (
          <div className="inline-flex items-center gap-1 text-xs text-muted-foreground">
            <Clock className="h-3 w-3" />
            <span>
              {formatDuration(durationMs, {
                integer: integerFormat,
                oneDecimal: oneDecimalFormat,
              })}
            </span>
          </div>
        )}
        {numTurns !== null && (
          <div className="inline-flex items-center gap-1 text-xs text-muted-foreground">
            <Repeat className="h-3 w-3" />
            <span>
              {t(
                ($) => {
                  return $.activity.events.turns;
                },
                {
                  count: numTurns,
                  formattedCount: numberFormat.format(numTurns),
                },
              )}
            </span>
          </div>
        )}
        {isNonArrayRecord(data.modelUsage) && (
          <ModelUsagePopover modelUsage={data.modelUsage} />
        )}
      </div>

      {/* Result text */}
      {result && (
        <div className="pt-1">
          <Markdown source={result} />
        </div>
      )}
    </div>
  );
}
