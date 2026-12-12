import type { ContextSnapshot } from "@okouai/core/node-tunnel/agent-context";
import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { createAgentContext } from "../../signals/agent-context.ts";
import {
  numberFormat$,
  percentFormat$,
} from "../../signals/locale-formatters.ts";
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
  signals: ReturnType<typeof createAgentContext>;
}) {
  const { t } = useTranslation();

  const snapshot = useGet(signals.snapshot$);
  const phase = useGet(signals.phase$);
  const running = useGet(thread.liveRunId$) === signals.runId;
  const mount = useSet(signals.mount$);
  const attempt = useGet(signals.attempt$);
  const retry = useSet(signals.retry$);
  const close = useSet(thread.sidebar.close$);
  const title = t(($) => {
    return $.agentContext.title;
  });
  const runtime = snapshot ? runtimeNames[snapshot.runtime ?? "codex"] : null;
  const status = {
    live: t(($) => {
      return $.agentContext.live;
    }),
    connecting: t(($) => {
      return $.agentContext.connecting;
    }),
    unavailable: t(($) => {
      return $.agentContext.unavailable;
    }),
  };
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
        {running ? <div key={attempt} ref={mount} /> : null}
        <div
          role="status"
          className={
            running && phase === "live"
              ? "sr-only"
              : "mb-4 text-sm text-muted-foreground"
          }
        >
          {!running
            ? t(($) => {
                return $.agentContext.ended;
              })
            : status[phase]}
        </div>
        {running && phase === "unavailable" ? (
          <Button className="mb-4" variant="outline" size="sm" onClick={retry}>
            {t(($) => {
              return $.agentContext.retry;
            })}
          </Button>
        ) : null}
        {snapshot ? (
          <div className="space-y-6 tabular-nums">
            <ContextUsage snapshot={snapshot} />
            <ContextBreakdown snapshot={snapshot} />
          </div>
        ) : null}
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
