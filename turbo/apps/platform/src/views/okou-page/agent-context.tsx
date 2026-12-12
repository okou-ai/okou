import type { RunWorkSection } from "../../signals/chat-page/run-work-folding.ts";
import { MarkdownEventBody } from "../components/markdown.tsx";
import {
  RUN_DIAGNOSTICS_RETENTION_DAYS,
  type RunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  compactNumberFormat$,
  oneDecimalFormat$,
  millisecondFormat$,
  numberFormat$,
  percentFormat$,
} from "../../signals/locale-formatters.ts";
import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Button, ElapsedTime } from "@okouai/ui";
import {
  useGet,
  useSet,
  useLoadable,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  diagnosticsEnabled$,
  type AgentContextSignals,
} from "../../signals/agent-context.ts";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";

const runtimeNames = {
  codex: "Codex",
  pi: "Pi",
  "claude-code": "Claude Code",
  antigravity: "Antigravity",
} as const;

function ContextUsage({ snapshot }: { snapshot: ContextSnapshot }) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const percent = useGet(percentFormat$);
  const { input, window: limit, runtime } = snapshot;
  const amount = input === null ? "—" : format.format(input);
  const ratio = limit && input !== null ? input / limit : null;
  const estimate = runtime === "pi" && input !== null ? "≈" : "";
  return (
    <div className="space-y-2">
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
        <div className="text-3xl font-medium tracking-tight">
          {ratio === null
            ? t(
                ($) => {
                  return $.agentContext.inputTokens;
                },
                { input: amount },
              )
            : estimate + percent.format(ratio)}
        </div>
        {limit && input !== null ? (
          <div className="text-sm text-muted-foreground">
            {t(
              ($) => {
                return $.agentContext.tokens;
              },
              { input: estimate + amount, limit: format.format(limit) },
            )}
          </div>
        ) : null}
      </div>
      {ratio === null ? null : (
        <div className="h-2 overflow-hidden rounded-full bg-muted">
          <div
            className="h-full rounded-full bg-primary transition-[width]"
            style={{ width: Math.min(100, 100 * ratio) + "%" }}
          />
        </div>
      )}
    </div>
  );
}

export function AgentContextPanel({
  thread,
  signals,
}: {
  thread: ChatPanelSignals;
  signals: AgentContextSignals;
}) {
  const { t } = useTranslation();

  const enabled = useLastResolved(diagnosticsEnabled$);
  const data = useLastLoadable(signals.diagnostics$);
  const section = useGet(signals.section$);
  const expired = useGet(signals.expired$);
  const running = useGet(signals.running$);
  const close = useSet(thread.sidebar.close$);

  if (!section) {
    return null;
  }
  const details =
    enabled && !expired && data.state === "hasData" ? data.data : undefined;
  const snapshot = details?.context;
  const usage = details?.usage;
  const title = t(($) => {
    return $.agentContext.title;
  });
  const runtime = snapshot ? runtimeNames[snapshot.runtime] : null;
  return (
    <section
      aria-label={title}
      className="flex h-full min-h-0 w-full flex-col bg-background"
    >
      <header className="flex min-h-14 items-center gap-2 border-b border-border/60 px-4">
        <h2 className="flex-1 text-sm font-medium">
          {runtime ? `${title} · ${runtime}` : title}
        </h2>
        <Button
          variant="quiet"
          size="icon-sm"
          onClick={close}
          aria-label={t(($) => {
            return $.actions.close;
          })}
        >
          <X size={16} />
        </Button>
      </header>
      <div className="min-h-0 flex-1 overflow-y-auto p-5">
        <div className="space-y-5 text-sm tabular-nums">
          <div className="flex items-center justify-between font-medium">
            {t(($) => {
              return $.agentContext.details;
            })}
            <span className="font-normal text-muted-foreground">
              {running
                ? t(($) => {
                    return $.agentContext.live;
                  })
                : t(($) => {
                    return $.agentContext.ended;
                  })}
            </span>
          </div>
          <RunStats
            section={section}
            running={running}
            durationOnly={expired || !enabled}
            usage={usage}
          />
          {!details ? <Availability signals={signals} /> : null}
          {usage ? <UsageRows usage={usage} /> : null}
          {snapshot ? (
            <div className="space-y-5 border-t border-border/60 pt-5">
              <ContextUsage snapshot={snapshot} />
              <ContextBreakdown snapshot={snapshot} />
            </div>
          ) : null}
          {!expired && enabled && section.stepCount > 0 ? (
            <RunSteps section={section} />
          ) : null}
        </div>
      </div>
    </section>
  );
}

function ContextBreakdown({ snapshot }: { snapshot: ContextSnapshot }) {
  const { t } = useTranslation();
  const percent = useGet(percentFormat$);
  const total = Object.values(snapshot.bytes).reduce((a, b) => {
    return a + b;
  }, 0);
  if (!total) {
    return null;
  }
  const categories = [
    [
      "results",
      t(($) => {
        return $.agentContext.results;
      }),
    ],
    [
      "calls",
      t(($) => {
        return $.agentContext.calls;
      }),
    ],
    [
      "instructions",
      t(($) => {
        return $.agentContext.instructions;
      }),
    ],
    [
      "user",
      t(($) => {
        return $.agentContext.user;
      }),
    ],
    [
      "assistant",
      t(($) => {
        return $.agentContext.assistant;
      }),
    ],
  ] as const;
  return (
    <div className="space-y-4 border-t border-border/60 pt-5">
      <h3 className="sr-only">
        {t(($) => {
          return $.agentContext.breakdown;
        })}
      </h3>
      {categories.map(([key, label]) => {
        if (!snapshot.bytes[key]) {
          return null;
        }
        const share = snapshot.bytes[key] / total;
        return (
          <div key={key} className="space-y-1.5">
            <div className="flex justify-between gap-2 text-sm">
              <span>{label}</span>
              <span className="text-muted-foreground">
                {percent.format(share)}
              </span>
            </div>
            <div className="h-1.5 overflow-hidden rounded-full bg-muted">
              <div
                className="h-full rounded-full bg-foreground/60 transition-[width]"
                style={{ width: 100 * share + "%" }}
              />
            </div>
          </div>
        );
      })}
    </div>
  );
}

type Usage = RunDiagnostics["usage"];
function tokenCount(usage: NonNullable<Usage>, format: Intl.NumberFormat) {
  return (
    format.format(
      usage.input + usage.cacheRead + usage.cacheCreation + usage.output,
    ) + (usage.partial ? "+" : "")
  );
}
function speed(usage: Usage, format: Intl.NumberFormat) {
  const timing = usage?.timing;
  return timing?.generationMs
    ? format.format((timing.generated * 1000) / timing.generationMs) + " t/s"
    : "—";
}
interface Times {
  startTime: number;
  endTime: number | undefined;
}
function RunDuration({
  startTime,
  endTime,
  label = false,
}: Times & { label?: boolean }) {
  const { t } = useTranslation();
  return (
    <ElapsedTime startTime={startTime} endTime={endTime}>
      {(elapsed) => {
        const seconds = Math.max(1, Math.floor(elapsed / 1000));
        const minutes = Math.floor(seconds / 60);
        const duration = minutes
          ? t(
              ($) => {
                return $.agentContext.minutesSeconds;
              },
              {
                minutes,
                seconds: seconds % 60,
              },
            )
          : t(
              ($) => {
                return $.chat.run.duration.secondsShort;
              },
              { count: seconds },
            );
        if (!label) {
          return duration;
        }
        return endTime === undefined
          ? t(
              ($) => {
                return $.chat.run.workingFor;
              },
              { duration },
            )
          : t(
              ($) => {
                return $.chat.run.workedFor;
              },
              { duration },
            );
      }}
    </ElapsedTime>
  );
}

export function RunSummary({
  signals,
  startTime,
  endTime,
}: Times & { signals: AgentContextSignals }) {
  const { t } = useTranslation();
  const data = useLastLoadable(signals.diagnostics$);
  const section = useGet(signals.section$);
  const expired = useGet(signals.expired$);
  const compact = useGet(compactNumberFormat$);
  const decimal = useGet(oneDecimalFormat$);
  const usage = data.state === "hasData" ? data.data?.usage : undefined;
  if (!section) {
    return null;
  }
  const latest = section.endTime === endTime;
  return (
    <span className="inline-flex flex-wrap items-center gap-x-1.5 text-sm tabular-nums text-muted-foreground/80">
      <span>
        <RunDuration
          label
          startTime={latest ? section.startTime : startTime}
          endTime={endTime}
        />
      </span>
      {latest && !expired && usage ? (
        <>
          <span aria-hidden>·</span>
          <span>
            {t(
              ($) => {
                return $.agentContext.inputTokens;
              },
              {
                input: tokenCount(usage, compact),
              },
            )}
          </span>
          <span aria-hidden>·</span>
          <span>{speed(usage, decimal)}</span>
        </>
      ) : null}
    </span>
  );
}
function RunStats({
  usage,
  section,
  running,
  durationOnly,
}: {
  usage: Usage;
  section: RunWorkSection;
  running: boolean;
  durationOnly: boolean;
}) {
  const { t } = useTranslation();
  const decimal = useGet(oneDecimalFormat$);
  const compact = useGet(compactNumberFormat$);
  const stats = [
    [
      t(($) => {
        return $.agentContext.duration;
      }),
      <RunDuration
        key="time"
        startTime={section.startTime}
        endTime={running ? undefined : section.endTime}
      />,
    ],
    [
      t(($) => {
        return $.agentContext.total;
      }),
      usage ? tokenCount(usage, compact) : "—",
    ],
    [
      t(($) => {
        return $.agentContext.speed;
      }),
      speed(usage, decimal),
    ],
  ] as const;
  return (
    <div className="grid grid-cols-3 gap-2">
      {stats.slice(0, durationOnly ? 1 : 3).map(([label, value]) => {
        return (
          <div key={label}>
            <div className="text-xs text-muted-foreground">{label}</div>
            <div className="mt-1 text-lg font-medium tracking-tight">
              {value}
            </div>
          </div>
        );
      })}
    </div>
  );
}
function UsageRows({ usage }: { usage: NonNullable<Usage> }) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  const percent = useGet(percentFormat$);
  const ms = useGet(millisecondFormat$);
  const timing = usage.timing;
  const input = usage.input + usage.cacheRead + usage.cacheCreation;
  const rows = [
    [
      t(($) => {
        return $.agentContext.uncached;
      }),
      format.format(usage.input),
    ],
    [
      t(($) => {
        return $.agentContext.read;
      }),
      format.format(usage.cacheRead),
    ],
    [
      t(($) => {
        return $.agentContext.write;
      }),
      format.format(usage.cacheCreation),
    ],
    [
      t(($) => {
        return $.agentContext.output;
      }),
      format.format(usage.output),
    ],
    [
      t(($) => {
        return $.agentContext.hit;
      }),
      input ? percent.format(usage.cacheRead / input) : "—",
    ],
    [
      t(($) => {
        return $.agentContext.requests;
      }),
      format.format(usage.requests),
    ],
    [
      t(($) => {
        return $.agentContext.calls;
      }),
      timing ? format.format(timing.toolCalls) : "—",
    ],
    [
      t(($) => {
        return $.agentContext.first;
      }),
      timing?.firstTokenMs === undefined ? "—" : ms.format(timing.firstTokenMs),
    ],
  ] as const;
  return (
    <div className="space-y-1.5">
      {rows.map(([label, value]) => {
        return (
          <div key={label} className="flex justify-between gap-2">
            <span className="text-muted-foreground">{label}</span>
            {value}
          </div>
        );
      })}
      {usage.partial ? (
        <p className="pt-2 text-xs text-muted-foreground">
          {t(($) => {
            return $.agentContext.partial;
          })}
        </p>
      ) : null}
    </div>
  );
}
function RunSteps({ section }: { section: RunWorkSection }) {
  const { t } = useTranslation();
  const format = useGet(numberFormat$);
  return (
    <details className="border-t border-border/60 pt-3">
      <summary className="cursor-pointer rounded-lg px-2 py-2 hover:bg-state-hover">
        {t(
          ($) => {
            return $.activity.events.steps;
          },
          {
            count: section.stepCount,
            formattedCount: format.format(section.stepCount),
          },
        )}
      </summary>
      <div className="space-y-3 px-2 py-2">
        {section.hiddenGroups.flatMap((group) => {
          return group.events.map((event) => {
            return event.tree ? (
              <MarkdownEventBody
                key={event.id}
                chatBubble
                tree={event.tree}
                mediaPreview
              />
            ) : null;
          });
        })}
      </div>
    </details>
  );
}
function Availability({ signals }: { signals: AgentContextSignals }) {
  const { t } = useTranslation();
  const enabled = useLastResolved(diagnosticsEnabled$);
  const data = useLoadable(signals.diagnostics$);
  const expired = useGet(signals.expired$);
  const running = useGet(signals.running$);
  const retry = useSet(signals.connect$);
  const details = data.state === "hasData" ? data.data : undefined;
  return (
    <>
      {running && enabled && !details ? (
        <div role="status" className="text-muted-foreground">
          {data.state !== "loading" ? (
            <>
              {t(($) => {
                return $.agentContext.unavailable;
              })}{" "}
              <Button
                variant="quiet"
                size="sm"
                onClick={() => {
                  return retry();
                }}
              >
                {t(($) => {
                  return $.agentContext.retry;
                })}
              </Button>
            </>
          ) : (
            t(($) => {
              return $.agentContext.connecting;
            })
          )}
        </div>
      ) : null}
      {expired ? (
        <p className="text-muted-foreground">
          {t(
            ($) => {
              return $.agentContext.expired;
            },
            {
              days: RUN_DIAGNOSTICS_RETENTION_DAYS,
            },
          )}
        </p>
      ) : null}
      {!expired &&
      (!enabled || (!running && !details && data.state !== "loading")) ? (
        <p className="text-muted-foreground">
          {t(($) => {
            return $.agentContext.missing;
          })}
        </p>
      ) : null}
    </>
  );
}
