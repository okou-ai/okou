import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { Button, cn, Input, Skeleton } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Bot,
  Copy,
  MonitorOff,
  RefreshCw,
  Settings,
  Terminal,
  Wrench,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import { detach, Reason } from "../../signals/utils.ts";
import {
  classifyHooksSetup,
  connectionHostKindById$,
  localAgentCountdownNow$,
  localAgentPanelState$,
  localAgentSummaries$,
  localApprovalDenyDraft$,
  localApprovalExpandedId$,
  matchFolderAgentSummary,
  resolveLocalApproval$,
  setDenyReasonText$,
  toggleApprovalExpanded$,
  toggleDenyReason$,
  type Harness,
  type HooksSetupState,
  type LocalAgentHostKind,
  type LocalAgentSession,
  type PendingApproval,
  type SessionStatus,
} from "../../signals/projects/project-local-agent.ts";

const STANDALONE_HOOKS_FIX_COMMAND = "okou-node doctor --fix";
const DESKTOP_HOOKS_FIX_COMMAND =
  "/Applications/Okou.app/Contents/Helpers/okou-node doctor --fix";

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

function formatCountdown(remainingMs: number): string {
  const totalSec = Math.max(0, Math.ceil(remainingMs / 1000));
  const minutes = Math.floor(totalSec / 60);
  const seconds = totalSec % 60;
  return `${minutes}:${String(seconds).padStart(2, "0")}`;
}

function formatElapsed(sinceMs: number, currentMs: number): string {
  const diffSec = Math.max(0, Math.floor((currentMs - sinceMs) / 1000));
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
  const summaries = useGet(localAgentSummaries$);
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
      <span
        aria-label={label}
        title={label}
        className="flex shrink-0 items-center gap-1 rounded-full bg-amber-500/12 px-1.5 py-0.5 font-mono text-[11px] font-medium tabular-nums text-amber-700 dark:text-amber-300"
      >
        <span aria-hidden className="size-1.5 rounded-full bg-amber-500" />
        {counts.waiting}
      </span>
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
      <span
        aria-label={label}
        title={label}
        className="flex shrink-0 items-center gap-1 rounded-full bg-emerald-500/12 px-1.5 py-0.5 font-mono text-[11px] font-medium tabular-nums text-emerald-700 dark:text-emerald-300"
      >
        <span
          aria-hidden
          className="size-1.5 rounded-full bg-emerald-500 motion-safe:animate-pulse"
        />
        {counts.running}
      </span>
    );
  }
  return null;
}

function ApprovalCountdown({ expiresAtMs }: { readonly expiresAtMs: number }) {
  const currentMs = useGet(localAgentCountdownNow$);
  const remainingMs = Math.max(0, expiresAtMs - currentMs);
  const urgent = remainingMs <= 20_000;
  return (
    <span
      className={cn(
        "ml-auto shrink-0 font-mono text-xs tabular-nums",
        urgent ? "text-amber-700 dark:text-amber-300" : "text-muted-foreground",
      )}
    >
      {formatCountdown(remainingMs)}
    </span>
  );
}

function ApprovalActions({
  approval,
  reasonOpen,
  reasonText,
}: {
  readonly approval: PendingApproval;
  readonly reasonOpen: boolean;
  readonly reasonText: string;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const toggleDenyReason = useSet(toggleDenyReason$);
  const setDenyReasonText = useSet(setDenyReasonText$);
  const [actionLoadable, resolveApproval] = useLoadableSet(
    resolveLocalApproval$,
  );
  const submitting = actionLoadable.state === "loading";

  return (
    <>
      {reasonOpen && (
        <div className="mt-2">
          <Input
            className="h-8 text-xs"
            value={reasonText}
            disabled={submitting}
            placeholder={t(($) => {
              return $.projectGit.denyReasonPlaceholder;
            })}
            aria-label={t(($) => {
              return $.projectGit.denyReasonPlaceholder;
            })}
            onChange={(event) => {
              setDenyReasonText(approval.id, event.currentTarget.value);
            }}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !submitting) {
                event.preventDefault();
                detach(
                  resolveApproval(
                    {
                      approvalId: approval.id,
                      decision: "deny",
                      reason: reasonText,
                    },
                    signal,
                  ),
                  Reason.DomCallback,
                );
              }
            }}
          />
        </div>
      )}

      <div className="mt-2.5 flex items-center gap-1.5">
        <Button
          type="button"
          variant="default"
          size="xs"
          pending={submitting}
          disabled={submitting}
          onClick={() => {
            detach(
              resolveApproval(
                {
                  approvalId: approval.id,
                  decision: "allow",
                },
                signal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.projectGit.allow;
          })}
        </Button>
        <Button
          type="button"
          variant="neutral"
          size="xs"
          disabled={submitting}
          onClick={() => {
            detach(
              resolveApproval(
                {
                  approvalId: approval.id,
                  decision: "deny",
                  reason: reasonOpen ? reasonText : undefined,
                },
                signal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.projectGit.deny;
          })}
        </Button>
        <Button
          type="button"
          variant="quiet"
          size="xs"
          disabled={submitting}
          className="ml-auto text-xs"
          onClick={() => {
            toggleDenyReason(approval.id);
          }}
        >
          {reasonOpen
            ? t(($) => {
                return $.projectGit.cancel;
              })
            : t(($) => {
                return $.projectGit.denyWithReason;
              })}
        </Button>
      </div>
    </>
  );
}

function ApprovalCard({
  approval,
  extraCount,
}: {
  readonly approval: PendingApproval;
  readonly extraCount: number;
}) {
  const { t } = useTranslation();
  const harnessName = useHarnessLabel(approval.harness);
  const expandedId = useGet(localApprovalExpandedId$);
  const denyDraft = useGet(localApprovalDenyDraft$);
  const toggleExpanded = useSet(toggleApprovalExpanded$);
  const expanded = expandedId === approval.id;
  const reasonOpen =
    denyDraft?.approvalId === approval.id && denyDraft.open === true;
  const reasonText =
    denyDraft?.approvalId === approval.id ? denyDraft.text : "";

  return (
    <section
      aria-label={`${harnessName} ${approval.toolName}`}
      data-testid="local-agent-approval-slot"
      className="mx-3 mb-2 shrink-0 rounded-2xl border border-amber-500/30 bg-gray-50 p-3 dark:bg-muted/40"
    >
      <div className="flex items-center gap-1.5 text-xs">
        <span
          aria-hidden
          className="size-2 shrink-0 rounded-full bg-amber-500"
        />
        <span className="truncate font-medium text-foreground">
          {harnessName}
        </span>
        <span className="shrink-0 rounded-md bg-background px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground">
          {approval.toolName}
        </span>
        {extraCount > 0 && (
          <span className="shrink-0 rounded-full bg-amber-500/15 px-1.5 py-0.5 font-mono text-[11px] font-medium tabular-nums text-amber-800 dark:text-amber-300">
            {t(
              ($) => {
                return $.projectGit.queueMore;
              },
              { n: extraCount },
            )}
          </span>
        )}
        <ApprovalCountdown expiresAtMs={approval.expiresAtMs} />
      </div>

      {approval.command && (
        <button
          type="button"
          aria-expanded={expanded}
          aria-label={
            expanded
              ? t(($) => {
                  return $.projectGit.collapseCommand;
                })
              : t(($) => {
                  return $.projectGit.expandCommand;
                })
          }
          onClick={() => {
            toggleExpanded(approval.id);
          }}
          className="mt-2 block w-full rounded-xl border border-border bg-background px-2.5 py-2 text-left font-mono text-xs text-foreground transition-colors hover:bg-state-hover"
        >
          <span
            className={
              expanded
                ? "block whitespace-pre-wrap break-all"
                : "line-clamp-2 break-all"
            }
          >
            {approval.command}
          </span>
        </button>
      )}

      <ApprovalActions
        approval={approval}
        reasonOpen={reasonOpen}
        reasonText={reasonText}
      />
    </section>
  );
}

export function LocalAgentApprovalSlot() {
  const panelState = useGet(localAgentPanelState$);
  if (panelState.kind !== "ready") {
    return null;
  }
  const [head, ...rest] = panelState.snapshot.approvals;
  if (!head) {
    return null;
  }
  return <ApprovalCard approval={head} extraCount={rest.length} />;
}

function SessionCard({
  session,
  currentMs,
}: {
  readonly session: LocalAgentSession;
  readonly currentMs: number;
}) {
  const harnessName = useHarnessLabel(session.harness);
  return (
    <article
      data-agent-session={session.key}
      className="rounded-2xl border border-border bg-gray-50 px-3 py-2.5 dark:bg-muted/30"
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
        <span className="ml-auto shrink-0 font-mono text-[11px] tabular-nums text-muted-foreground">
          {formatElapsed(session.updatedAtMs, currentMs)}
        </span>
      </div>

      {session.activity && (
        <p
          title={session.activity}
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

function CopyableCommand({ command }: { command: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex max-w-full items-center gap-1.5 rounded-xl border border-border bg-gray-50 py-1.5 pl-3 pr-1.5 font-mono text-xs text-foreground dark:bg-muted/40">
      <Terminal
        aria-hidden
        className="size-3.5 shrink-0 text-muted-foreground"
      />
      <span className="min-w-0 truncate" title={command}>
        {command}
      </span>
      <Button
        type="button"
        variant="quiet"
        size="icon-2xs"
        showTooltip
        aria-label={t(($) => {
          return $.projectGit.copyCommand;
        })}
        onClick={() => {
          detach(navigator.clipboard.writeText(command), Reason.DomCallback);
        }}
      >
        <Copy className="size-3.5" />
      </Button>
    </div>
  );
}

function HooksSetupEmptyState({
  setupState,
  hostKind,
}: {
  setupState: Exclude<HooksSetupState, "ready">;
  hostKind: LocalAgentHostKind;
}) {
  const { t } = useTranslation();

  if (setupState === "no_cli") {
    return (
      <div
        role="status"
        className="m-auto flex max-w-xs flex-col items-center gap-2 px-6 pb-12 text-center text-sm"
      >
        <Bot aria-hidden className="size-6 text-muted-foreground" />
        <p className="font-medium">
          {t(($) => {
            return $.projectGit.agentsNoCli;
          })}
        </p>
        <p className="text-[13px] leading-5 text-muted-foreground">
          {t(($) => {
            return $.projectGit.agentsNoCliHint;
          })}
        </p>
      </div>
    );
  }

  if (hostKind === "desktop") {
    const outdated = setupState === "outdated";
    return (
      <div
        role="status"
        className="m-auto flex max-w-xs flex-col items-center gap-2.5 px-6 pb-12 text-center text-sm"
      >
        <Settings aria-hidden className="size-6 text-muted-foreground" />
        <p className="font-medium">
          {outdated
            ? t(($) => {
                return $.projectGit.desktopAgentsOutdated;
              })
            : t(($) => {
                return $.projectGit.desktopAgentsNotEnabled;
              })}
        </p>
        <p className="text-[13px] leading-5 text-muted-foreground">
          {outdated
            ? t(($) => {
                return $.projectGit.desktopAgentsUpdateHint;
              })
            : t(($) => {
                return $.projectGit.desktopAgentsEnableHint;
              })}
        </p>
        <details className="mt-1 w-full text-xs text-muted-foreground">
          <summary className="cursor-pointer select-none hover:text-foreground">
            {t(($) => {
              return $.projectGit.desktopTerminalFallback;
            })}
          </summary>
          <div className="mt-2 flex justify-center">
            <CopyableCommand command={DESKTOP_HOOKS_FIX_COMMAND} />
          </div>
        </details>
      </div>
    );
  }

  const standaloneTitle =
    setupState === "outdated"
      ? t(($) => {
          return $.projectGit.hooksOutdated;
        })
      : setupState === "untrusted"
        ? t(($) => {
            return $.projectGit.hooksUntrusted;
          })
        : t(($) => {
            return $.projectGit.hooksMissing;
          });

  return (
    <div
      role="status"
      className="m-auto flex max-w-xs flex-col items-center gap-3 px-6 pb-12 text-center text-sm"
    >
      <Wrench aria-hidden className="size-6 text-muted-foreground" />
      <p className="font-medium">{standaloneTitle}</p>
      <CopyableCommand command={STANDALONE_HOOKS_FIX_COMMAND} />
    </div>
  );
}

export function LocalAgentListView({
  connectionId,
}: {
  connectionId: string | null | undefined;
}) {
  const { t } = useTranslation();
  const panelState = useGet(localAgentPanelState$);
  const currentMs = useGet(localAgentCountdownNow$);
  const hostKinds = useLastLoadable(connectionHostKindById$);

  if (panelState.kind === "connecting") {
    return <LoadingAgents />;
  }

  if (panelState.kind === "offline") {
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

  if (panelState.kind === "unsupported") {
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

  const { sessions, hooks } = panelState.snapshot;

  if (sessions.length === 0) {
    const setupState = classifyHooksSetup(hooks);
    if (setupState !== "ready") {
      if (setupState !== "no_cli" && hostKinds.state === "loading") {
        return <LoadingAgents />;
      }
      const hostKind: LocalAgentHostKind =
        hostKinds.state === "hasData" && connectionId
          ? (hostKinds.data.get(connectionId) ?? "standalone")
          : "standalone";
      return (
        <HooksSetupEmptyState setupState={setupState} hostKind={hostKind} />
      );
    }
    return (
      <div
        role="status"
        className="m-auto flex flex-col items-center gap-2 px-6 pb-12 text-center text-sm"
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
        return (
          <SessionCard
            key={session.key}
            session={session}
            currentMs={currentMs}
          />
        );
      })}
    </div>
  );
}
