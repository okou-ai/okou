import { Badge, cn, ElapsedTime, Skeleton } from "@okouai/ui";
import { useGet } from "ccstate-react";
import { Bot, MonitorOff, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  folderAgentBadgeKey,
  localAgentSummaries$,
  matchFolderAgentSummary,
  type Harness,
  type LocalAgentPanel,
  type LocalAgentSession,
  type SessionStatus,
} from "../../signals/projects/project-local-agent.ts";

function useHarnessLabel(harness: Harness): string {
  const { t } = useTranslation();
  switch (harness) {
    case "claude": {
      return t(($) => {
        return $.projectGit.harnessClaude;
      });
    }
    case "codex": {
      return t(($) => {
        return $.projectGit.harnessCodex;
      });
    }
    case "antigravity": {
      return t(($) => {
        return $.projectGit.harnessAntigravity;
      });
    }
  }
}

function statusDotClass(status: SessionStatus): string {
  switch (status) {
    case "waiting_approval": {
      return "bg-amber-500";
    }
    case "running": {
      return "bg-emerald-500 motion-safe:animate-pulse";
    }
    case "error": {
      return "bg-red-500";
    }
    case "done":
    case "idle": {
      return "bg-muted-foreground/40";
    }
  }
}

function formatElapsed(elapsedMs: number): string {
  const diffSec = Math.max(0, Math.floor(elapsedMs / 1000));
  if (diffSec < 60) {
    return `${diffSec}s`;
  }
  const minutes = Math.floor(diffSec / 60);
  if (minutes < 60) {
    return `${minutes}m`;
  }
  const hours = Math.floor(minutes / 60);
  return `${hours}h`;
}

export function LocalAgentSidebarBadge({
  connectionId,
  path,
}: {
  readonly connectionId: string | null | undefined;
  readonly path: string | null | undefined;
}) {
  const { t } = useTranslation();
  const summaries = useGet(localAgentSummaries$, {
    equalityFn: (previous, next) => {
      return (
        folderAgentBadgeKey(previous, connectionId, path) ===
        folderAgentBadgeKey(next, connectionId, path)
      );
    },
  });
  if (!connectionId || !path) {
    return null;
  }
  const counts = matchFolderAgentSummary(summaries.get(connectionId), path);
  if (!counts) {
    return null;
  }
  if (counts.waiting > 0) {
    const label = t(
      ($) => {
        return $.projectGit.agentsWaiting;
      },
      { n: counts.waiting },
    );
    return (
      <Badge
        aria-label={label}
        className="shrink-0 rounded-full border-transparent bg-amber-500/12 px-1.5 font-mono text-[11px] font-medium tabular-nums text-amber-700 dark:text-amber-300"
      >
        <span aria-hidden className="size-1.5 rounded-full bg-amber-500" />
        {counts.waiting}
      </Badge>
    );
  }
  if (counts.running > 0) {
    const label = t(
      ($) => {
        return $.projectGit.agentsRunning;
      },
      { n: counts.running },
    );
    return (
      <Badge
        aria-label={label}
        className="shrink-0 rounded-full border-transparent bg-emerald-500/12 px-1.5 font-mono text-[11px] font-medium tabular-nums text-emerald-700 dark:text-emerald-300"
      >
        <span
          aria-hidden
          className="size-1.5 rounded-full bg-emerald-500 motion-safe:animate-pulse"
        />
        {counts.running}
      </Badge>
    );
  }
  return null;
}

function SessionCard({ session }: { readonly session: LocalAgentSession }) {
  const harnessName = useHarnessLabel(session.harness);
  return (
    <article
      data-agent-session={session.key}
      className="rounded-2xl border border-border bg-card px-3 py-2.5"
    >
      <div className="flex items-center gap-2 text-xs">
        <span
          aria-hidden
          className={cn(
            "size-2 shrink-0 rounded-full",
            statusDotClass(session.status),
          )}
        />
        <span className="truncate font-medium text-foreground">
          {harnessName}
        </span>
        <ElapsedTime
          startTime={session.updatedAtMs}
          className="ml-auto shrink-0 font-mono text-[11px] tabular-nums text-muted-foreground"
        >
          {(elapsedMs) => {
            return formatElapsed(elapsedMs);
          }}
        </ElapsedTime>
      </div>

      {session.activity && (
        <p
          className={cn(
            "mt-1.5 text-xs leading-relaxed text-muted-foreground",
            session.status === "running" ||
              session.status === "waiting_approval"
              ? "truncate font-mono text-foreground"
              : "line-clamp-2",
          )}
        >
          {session.activity}
        </p>
      )}

      {session.subagents.length > 0 && (
        <ul className="mt-2 space-y-1 border-l border-border pl-3">
          {session.subagents.map((sub) => {
            return (
              <li
                key={sub.id}
                className="flex items-center gap-1.5 text-xs text-muted-foreground"
              >
                <span
                  aria-hidden
                  className={cn(
                    "size-1.5 shrink-0 rounded-full",
                    statusDotClass(sub.status),
                  )}
                />
                <span className="truncate">{sub.name}</span>
              </li>
            );
          })}
        </ul>
      )}
    </article>
  );
}

function LoadingAgents() {
  return (
    <div aria-busy="true" className="flex flex-col gap-3 p-4">
      <Skeleton className="h-14 w-full rounded-2xl" />
      <Skeleton className="h-14 w-full rounded-2xl" />
    </div>
  );
}

export function LocalAgentListView({
  localAgent,
}: {
  readonly localAgent: LocalAgentPanel;
}) {
  const { t } = useTranslation();
  const kind = useGet(localAgent.kind$);
  const sessions = useGet(localAgent.sessions$);

  if (kind === "connecting") {
    return <LoadingAgents />;
  }

  if (kind === "offline") {
    return (
      <div
        role="status"
        className="m-auto flex flex-col items-center px-6 pb-12 text-center text-sm"
      >
        <MonitorOff aria-hidden className="mb-3 size-6 text-muted-foreground" />
        <p className="font-medium">
          {t(($) => {
            return $.projectGit.offline;
          })}
        </p>
      </div>
    );
  }

  if (kind === "unsupported") {
    return (
      <div
        role="status"
        className="m-auto flex flex-col items-center px-6 pb-12 text-center text-sm"
      >
        <RefreshCw aria-hidden className="mb-3 size-6 text-muted-foreground" />
        <p className="font-medium">
          {t(($) => {
            return $.projectGit.agentsUnsupported;
          })}
        </p>
      </div>
    );
  }

  if (sessions.length === 0) {
    return (
      <div
        role="status"
        className="m-auto flex max-w-xs flex-col items-center gap-2 px-6 pb-12 text-center text-sm"
      >
        <Bot aria-hidden className="size-6 text-muted-foreground" />
        <p className="font-medium">
          {t(($) => {
            return $.projectGit.noAgents;
          })}
        </p>
      </div>
    );
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col gap-2 overflow-y-auto px-3 pb-3">
      {sessions.map((session) => {
        return <SessionCard key={session.key} session={session} />;
      })}
    </div>
  );
}
