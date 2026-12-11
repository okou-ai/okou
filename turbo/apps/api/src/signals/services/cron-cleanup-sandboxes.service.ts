import { CANCELLATION_RECOVERY_STALE_AFTER_MS } from "@okouai/api-contracts/contracts/runners";
import type { AgentRunLaunchSnapshot } from "@okouai/db/jsonb-contracts/agent-run-session-conversation";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  gte,
  inArray,
  isNotNull,
  isNull,
  ne,
  or,
} from "drizzle-orm";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  publishCancelToRunnerGroup,
  publishRunQueueChangedForOrgSafely,
} from "../external/realtime";
import { settle, settleIncludingAbort, tapError } from "../utils";
import { expireRunTimeBudgetInput$ } from "./active-input-delivery.service";
import { dispatchCompleteSideEffects$ } from "./agent-run-lifecycle.service";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";
import { scheduleReleasedSlotPicks$ } from "./pick-chat-run.service";
import { cancelRun$ } from "./agent-run-cancellation.service";
import { commitStaleRunTimeout$ } from "./agent-run-terminal-transition.service";
import { drainStaleCanonicalDiscordIngress$ } from "./canonical-discord-ingress-processor.service";
import { drainStaleCanonicalFeishuIngress$ } from "./canonical-feishu-ingress-processor.service";
import { drainStaleCanonicalSlackIngress$ } from "./canonical-slack-ingress-processor.service";
import { pickAllQueuedOrgs$ } from "./chat-thread-queue-drain.service";
import { retryPendingFeishuConnectWelcomes$ } from "./feishu-welcome.service";
import { releaseStaleTerminalActiveAgentRuns$ } from "./run-activity.service";
import {
  deleteThreadlessRunIfStillEligible$,
  type ThreadlessRunCandidate,
} from "./threadless-run-cleanup.service";

import { dispatchCancelSideEffects$ } from "./run-cancel.service";
import { cleanupExpiredOnboardingDrafts$ } from "./onboarding-draft.service";
import { cleanupExpiredExportJobs$ } from "./user-export-cleanup.service";
import { cleanupStaleRunnerState$ } from "./runner-state-cleanup.service";

const L = logger("CronCleanupSandboxes");

const HEARTBEAT_TIMEOUT_MS = 2 * 60 * 1000;
const PENDING_TIMEOUT_MS = 5 * 60 * 1000;
const CONNECTOR_DIAGNOSTIC_REGISTRATION_CLEANUP_BATCH_SIZE = 20;
const TERMINAL_RUN_STATUSES = [
  "completed",
  "failed",
  "timeout",
  "cancelled",
] as const;

const threadlessLog = logger("ThreadlessRunCleanup");

const THREADLESS_ACTIVE_RUN_STATUSES = ["pending", "running"] as const;
const THREADLESS_TERMINAL_RUN_STATUSES = [
  "completed",
  "failed",
  "cancelled",
  "timeout",
] as const;

const THREADLESS_RUN_SWEEP_LIMIT = 20;

// The audited legacy cohort predates this issue. It must remain untouched until
// a separately gated data migration. Newer runs are unambiguously forward
// lifecycle rows. Older runs enter the forward cohort only when their durable
// chat callback can be matched to a post-cutoff thread-deletion tombstone.
const THREADLESS_RUN_FORWARD_CUTOFF_ISO = "2026-08-03T05:40:26.000Z";

interface ThreadlessRunCleanupError {
  readonly runId: string;
  readonly error: string;
}

interface ThreadlessRunCleanupResult {
  readonly discovered: number;
  readonly cancelled: number;
  readonly waiting: number;
  readonly deleted: number;
  readonly failed: number;
  readonly errors: readonly ThreadlessRunCleanupError[];
}

function isActiveStatus(status: string): boolean {
  return (THREADLESS_ACTIVE_RUN_STATUSES as readonly string[]).includes(status);
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function threadlessRunCandidateReadPlan() {
  const forwardCutoff = new Date(THREADLESS_RUN_FORWARD_CUTOFF_ISO);
  return {
    selection: {
      runId: activeAgentRuns.runId,
      orgId: activeAgentRuns.orgId,
      userId: activeAgentRuns.userId,
      status: activeAgentRuns.status,
      completedAt: activeAgentRuns.lastHeartbeatAt,
      cancellationRecoveryCompleted:
        activeAgentRuns.cancellationRecoveryCompleted,
    },
    conditions: [
      isNotNull(activeAgentRuns.triggerSource),
      isNull(activeAgentRuns.chatThreadId),
      ne(activeAgentRuns.triggerSource, "test"),
      inArray(activeAgentRuns.status, [
        ...THREADLESS_ACTIVE_RUN_STATUSES,
        ...THREADLESS_TERMINAL_RUN_STATUSES,
      ]),
      gte(activeAgentRuns.createdAt, forwardCutoff),
    ],
  };
}

function quietWindowElapsed(
  candidate: ThreadlessRunCandidate,
  quietBefore: Date,
): boolean {
  return candidate.completedAt !== null && candidate.completedAt <= quietBefore;
}

interface CleanupResult {
  readonly runId: string;
  readonly sandboxId: string | null;
  readonly status: "cleaned" | "error";
  readonly error?: string;
  readonly reason?: string;
}

interface CleanupSandboxesResult {
  readonly cleaned: number;
  readonly errors: number;
  readonly results: readonly CleanupResult[];
  readonly exportJobsCleaned: number;
  readonly exportJobsStuck: number;
  readonly threadlessRuns: ThreadlessRunCleanupResult;
}

interface StaleRun {
  readonly launchSnapshot: AgentRunLaunchSnapshot | null;
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly status: string;
  readonly sandboxId: string | null;
  readonly runnerGroup: string | null;
  readonly chatThreadId: string | null;
  readonly triggerSource: string | null;
  readonly prompt: string;
  readonly modelProvider: string | null;
  readonly modelRuntimeProvider: string | null;
  readonly selectedModel: string | null;
  readonly lastEventSequence: number | null;
  readonly autonomyBudget: number | null;
  readonly lastHeartbeatAt: Date;
}

interface CleanupCutoffs {
  readonly running: Date;
  readonly pending: Date;
}

interface MaintenanceTerminalSideEffectsInput {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string | null;
  readonly runSnapshot?: TerminalRunCallbackSnapshot;
  readonly deliveryNotification?: {
    readonly userId: string;
    readonly chatThreadId: string;
    readonly chatEventsAppended: boolean;
  };
}

function staleRunCutoff(run: StaleRun, cutoffs: CleanupCutoffs): Date {
  if (run.status === "pending") {
    return cutoffs.pending;
  }

  return cutoffs.running;
}

function isExpiredRun(run: StaleRun, cutoffs: CleanupCutoffs): boolean {
  return run.lastHeartbeatAt < staleRunCutoff(run, cutoffs);
}

const dispatchMaintenanceTerminalSideEffects$ = command(
  async (
    { set },
    input: MaintenanceTerminalSideEffectsInput,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      dispatchCompleteSideEffects$,
      {
        kind: "terminal",
        firstTerminalTransition: true,
        runId: input.runId,
        orgId: input.orgId,
        userId: input.userId,
        chatThreadId: input.chatThreadId,
        status: "failed",
        ...(input.runSnapshot ? { runSnapshot: input.runSnapshot } : {}),
        ...(input.deliveryNotification
          ? { deliveryNotification: input.deliveryNotification }
          : {}),
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

const cleanupSingleRun$ = command(
  async (
    { set },
    run: StaleRun,
    cutoffs: CleanupCutoffs,
    signal: AbortSignal,
  ): Promise<CleanupResult | undefined> => {
    const timeoutReason =
      run.status === "pending"
        ? "Run timed out while pending (never started)"
        : "Run timed out (no heartbeat)";
    const cutoff = staleRunCutoff(run, cutoffs);
    const committed = await set(commitStaleRunTimeout$, run, cutoff, signal);
    signal.throwIfAborted();

    if (!committed) {
      L.debug("Run already transitioned, skipping timeout", { runId: run.id });
      return undefined;
    }
    const budgetExpired =
      committed.previousStatus === "running" && committed.chatThreadId !== null
        ? await set(
            expireRunTimeBudgetInput$,
            { runId: run.id, chatThreadId: committed.chatThreadId },
            signal,
          )
        : false;

    await publishRunQueueChangedForOrgSafely(committed.orgId);
    signal.throwIfAborted();

    if (committed.previousStatus === "running" && committed.runnerGroup) {
      const cancellation = await settleIncludingAbort(
        publishCancelToRunnerGroup(committed.runnerGroup, run.id, "hard"),
      );
      signal.throwIfAborted();
      if (!cancellation.ok) {
        L.error("Failed to publish timeout cancel to runner group", {
          runId: run.id,
          runnerGroup: committed.runnerGroup,
          error: cancellation.error,
        });
      }
    }

    const sideEffects = await settle(
      set(
        dispatchMaintenanceTerminalSideEffects$,
        {
          runId: run.id,
          orgId: committed.orgId,
          userId: committed.userId,
          chatThreadId: committed.chatThreadId,
          runSnapshot: {
            chatThreadId: committed.chatThreadId,
            triggerSource: run.triggerSource,
            orgId: committed.orgId,
            userId: committed.userId,
            prompt: run.prompt,
            status: "timeout",
            failureReason: "unknown",
            modelProvider: run.modelProvider,
            modelRuntimeProvider: run.modelRuntimeProvider,
            selectedModel: run.selectedModel,
            lastEventSequence: run.lastEventSequence,
            latestResult: null,
            autonomyBudget: run.autonomyBudget,
            completedAt: nowDate(),
          },
          ...(committed.chatThreadId !== null
            ? {
                deliveryNotification: {
                  userId: committed.userId,
                  chatThreadId: committed.chatThreadId,
                  chatEventsAppended: budgetExpired,
                },
              }
            : {}),
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    set(scheduleReleasedSlotPicks$, committed.releasedSlots, signal);
    if (!sideEffects.ok) {
      throw sideEffects.error;
    }

    L.debug("Cleaned up expired run", {
      runId: run.id,
      status: run.status,
      sandboxId: committed.sandboxId,
      referenceTime: run.lastHeartbeatAt.toISOString(),
    });

    return {
      runId: run.id,
      sandboxId: committed.sandboxId,
      status: "cleaned",
      reason: timeoutReason,
    };
  },
);

const cleanupExpiredRuns$ = command(
  async (
    { set },
    runs: readonly StaleRun[],
    cutoffs: CleanupCutoffs,
    signal: AbortSignal,
  ): Promise<CleanupResult[]> => {
    const results: CleanupResult[] = [];
    for (const run of runs) {
      const cleanupResult = await settle(
        set(cleanupSingleRun$, run, cutoffs, signal),
      );
      signal.throwIfAborted();

      if (cleanupResult.ok) {
        if (cleanupResult.value) {
          results.push(cleanupResult.value);
        }
        continue;
      }

      const errorMessage =
        cleanupResult.error instanceof Error
          ? cleanupResult.error.message
          : "Unknown error";
      L.error("Failed to cleanup run", {
        runId: run.id,
        error: errorMessage,
      });
      results.push({
        runId: run.id,
        sandboxId: run.sandboxId,
        status: "error",
        error: errorMessage,
      });
    }
    return results;
  },
);

const redriveTerminalLifecycle$ = command(
  async function redriveTerminalLifecycle(
    { set },
    candidate: ThreadlessRunCandidate,
    signal: AbortSignal,
  ): Promise<void> {
    if (candidate.status === "cancelled") {
      const cancelResult = await set(
        cancelRun$,
        {
          runId: candidate.runId,
          userId: candidate.userId,
          orgId: candidate.orgId,
          runnerCancellationMode: "hard",
          preserveExistingCancellation: true,
        },
        signal,
      );
      signal.throwIfAborted();
      if ("alreadyCancelled" in cancelResult) {
        await set(dispatchCancelSideEffects$, cancelResult, signal);
        signal.throwIfAborted();
      }
    }

    await set(
      dispatchCompleteSideEffects$,
      {
        kind: "terminal",
        firstTerminalTransition: false,
        runId: candidate.runId,
        orgId: candidate.orgId,
        userId: candidate.userId,
        chatThreadId: null,
        status: candidate.status === "completed" ? "completed" : "failed",
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

const cleanupThreadlessRuns$ = command(
  async ({ set }, signal: AbortSignal): Promise<ThreadlessRunCleanupResult> => {
    const db = set(writeDb$);
    const currentTime = nowDate();
    const candidates = await (async (): Promise<
      readonly ThreadlessRunCandidate[]
    > => {
      const plan = threadlessRunCandidateReadPlan();
      const rows = await db
        .select(plan.selection)
        .from(activeAgentRuns)
        .where(and(...plan.conditions))
        .orderBy(asc(activeAgentRuns.createdAt), asc(activeAgentRuns.runId))
        .limit(THREADLESS_RUN_SWEEP_LIMIT);
      return rows.map((row) => {
        return {
          ...row,
          status: row.status ?? "pending",
        };
      });
    })();
    signal.throwIfAborted();

    let cancelled = 0;
    let waiting = 0;
    let deleted = 0;
    const errors: ThreadlessRunCleanupError[] = [];
    const quietBefore = new Date(
      currentTime.getTime() - CANCELLATION_RECOVERY_STALE_AFTER_MS,
    );

    for (const candidate of candidates) {
      const result = await settle(
        (async () => {
          if (isActiveStatus(candidate.status)) {
            const cancelResult = await set(
              cancelRun$,
              {
                runId: candidate.runId,
                userId: candidate.userId,
                orgId: candidate.orgId,
                runnerCancellationMode: "hard",
                preserveExistingCancellation: true,
              },
              signal,
            );
            signal.throwIfAborted();
            if (!("alreadyCancelled" in cancelResult)) {
              waiting++;
              return;
            }
            await set(dispatchCancelSideEffects$, cancelResult, signal);
            signal.throwIfAborted();
            cancelled++;
            return;
          }

          if (!quietWindowElapsed(candidate, quietBefore)) {
            waiting++;
            return;
          }

          await set(redriveTerminalLifecycle$, candidate, signal);
          signal.throwIfAborted();
          if (
            await set(
              deleteThreadlessRunIfStillEligible$,
              candidate,
              quietBefore,
            )
          ) {
            deleted++;
          } else {
            waiting++;
          }
        })(),
        signal,
      );
      if (!result.ok) {
        errors.push({
          runId: candidate.runId,
          error: errorMessage(result.error),
        });
      }
    }

    const cleanupResult = {
      discovered: candidates.length,
      cancelled,
      waiting,
      deleted,
      failed: errors.length,
      errors,
    };
    if (candidates.length > 0) {
      threadlessLog.debug("Threadless run cleanup completed", cleanupResult);
    }
    return cleanupResult;
  },
);

const cleanupGlobalMaintenance$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    // Release silent terminal runs first so the org pick can admit the
    // threads they held in the same pass.
    await set(releaseStaleTerminalActiveAgentRuns$, signal);
    signal.throwIfAborted();
    await set(pickAllQueuedOrgs$, signal);
    signal.throwIfAborted();
    await tapError(set(drainStaleCanonicalSlackIngress$, signal), (error) => {
      L.error("Failed to drain stale canonical Slack ingress", { error });
    });
    signal.throwIfAborted();
    await tapError(set(drainStaleCanonicalDiscordIngress$, signal), (error) => {
      L.error("Failed to drain stale canonical Discord ingress", { error });
    });
    signal.throwIfAborted();
    await tapError(set(drainStaleCanonicalFeishuIngress$, signal), (error) => {
      L.error("Failed to drain stale canonical Feishu ingress", { error });
    });
    signal.throwIfAborted();
    await tapError(set(retryPendingFeishuConnectWelcomes$, signal), (error) => {
      L.error("Failed to retry Feishu connect welcomes", { error });
    });
    signal.throwIfAborted();
  },
);

export const cleanupSandboxes$ = command(
  async ({ set }, signal: AbortSignal): Promise<CleanupSandboxesResult> => {
    const db = set(writeDb$);
    const currentTime = now();
    const runnerCleanup = await settle(
      set(cleanupStaleRunnerState$, new Date(currentTime), signal),
      signal,
    );
    if (!runnerCleanup.ok) {
      // Registry reclamation must not prevent Run timeout and queue recovery.
      // The next scheduled maintenance pass retries the same stale rows.
      L.error("Failed to clean stale Runner registrations", {
        error: errorMessage(runnerCleanup.error),
      });
    }
    const cutoffs = {
      running: new Date(currentTime - HEARTBEAT_TIMEOUT_MS),
      pending: new Date(currentTime - PENDING_TIMEOUT_MS),
    };

    L.debug("Checking for expired runs", {
      runningBefore: cutoffs.running.toISOString(),
      pendingBefore: cutoffs.pending.toISOString(),
    });

    const staleRows = await db
      .select({
        id: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
        userId: activeAgentRuns.userId,
        status: activeAgentRuns.status,
        launchSnapshot: activeAgentRuns.launchSnapshot,
        sandboxId: activeAgentRuns.sandboxId,
        runnerGroup: activeAgentRuns.runnerGroup,
        chatThreadId: activeAgentRuns.chatThreadId,
        triggerSource: activeAgentRuns.triggerSource,
        prompt: activeAgentRuns.prompt,
        modelProvider: activeAgentRuns.modelProvider,
        modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
        selectedModel: activeAgentRuns.selectedModel,
        lastEventSequence: activeAgentRuns.lastEventSequence,
        autonomyBudget: activeAgentRuns.autonomyBudget,
        lastHeartbeatAt: activeAgentRuns.lastHeartbeatAt,
      })
      .from(activeAgentRuns)
      .where(inArray(activeAgentRuns.status, ["pending", "running"]));
    signal.throwIfAborted();

    const staleRuns: StaleRun[] = staleRows.map((row) => {
      return {
        ...row,
        status: row.status ?? "pending",
        prompt: row.prompt ?? "",
      };
    });

    const expiredRuns = staleRuns.filter((run) => {
      return isExpiredRun(run, cutoffs);
    });

    // Run before expired-run timeouts so an active threadless run always
    // takes the hard-cancel path and can never become terminal and be deleted
    // within the same maintenance pass.
    const threadlessRuns = await set(cleanupThreadlessRuns$, signal);
    signal.throwIfAborted();

    await (async (signal: AbortSignal): Promise<number> => {
      const candidates = db
        .select({ runId: agentRunConnectorDiagnosticRegistrations.runId })
        .from(agentRunConnectorDiagnosticRegistrations)
        .leftJoin(
          activeAgentRuns,
          eq(
            activeAgentRuns.runId,
            agentRunConnectorDiagnosticRegistrations.runId,
          ),
        )
        .where(
          or(
            isNull(activeAgentRuns.runId),
            inArray(activeAgentRuns.status, TERMINAL_RUN_STATUSES),
          ),
        )
        .orderBy(
          agentRunConnectorDiagnosticRegistrations.createdAt,
          agentRunConnectorDiagnosticRegistrations.runId,
        )
        .limit(CONNECTOR_DIAGNOSTIC_REGISTRATION_CLEANUP_BATCH_SIZE);
      const deleted = await db
        .delete(agentRunConnectorDiagnosticRegistrations)
        .where(
          inArray(agentRunConnectorDiagnosticRegistrations.runId, candidates),
        )
        .returning({ runId: agentRunConnectorDiagnosticRegistrations.runId });
      signal.throwIfAborted();

      if (deleted.length > 0) {
        L.debug("Cleaned up terminal connector diagnostic registrations", {
          count: deleted.length,
        });
      }
      return deleted.length;
    })(signal);
    signal.throwIfAborted();
    await tapError(set(cleanupExpiredOnboardingDrafts$), () => {
      L.warn("Could not remove expired onboarding drafts");
    });
    signal.throwIfAborted();
    await set(cleanupGlobalMaintenance$, signal);
    signal.throwIfAborted();

    L.debug("Run timeout candidates", { count: expiredRuns.length });

    const results = await set(
      cleanupExpiredRuns$,
      expiredRuns,
      cutoffs,
      signal,
    );
    signal.throwIfAborted();

    const { exportJobsCleaned, exportJobsStuck } = await set(
      cleanupExpiredExportJobs$,
      signal,
    );

    return {
      cleaned: results.filter((result) => {
        return result.status === "cleaned";
      }).length,
      errors: results.filter((result) => {
        return result.status === "error";
      }).length,
      results,
      exportJobsCleaned,
      exportJobsStuck,
      threadlessRuns,
    };
  },
);
