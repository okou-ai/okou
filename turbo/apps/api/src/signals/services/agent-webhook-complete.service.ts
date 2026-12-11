import { waitUntil } from "../context/wait-until";
import { notifyPhoneUseOwner$ } from "./phone-use-notifications.service";
import {
  publishChatThreadMessageCreated$,
  projectCommittedChatThreadSearch$,
} from "./chat-event-publication.service";
import { env } from "../../lib/env";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import {
  runStatusSchema,
  type RunResult,
  type RunStatus,
} from "@okouai/api-contracts/contracts/runs";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import type { infer as zInfer } from "zod";
import { badRequestMessage, notFound } from "../../lib/error";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import type { SandboxAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import {
  publishChatThreadUsageChangedSafely,
  publishDesktopShellAuthorizationChangedSafely,
} from "../external/realtime";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { recordRunCompletionSnapshot } from "./run-context-snapshot.service";
import { tapError } from "../utils";
import { expireRunTimeBudgetInput$ } from "./active-input-delivery.service";
import { dispatchRunCallbacks$ } from "./agent-run-callback.service";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";
import {
  logAgentRunFailure,
  type AgentRunFailureLogSnapshot,
} from "./agent-run-failure-log.service";
import type { ReleasedRunSlot } from "./agent-run-terminal-transition.service";
import { completionPublicationPlan } from "./agent-run-completion-sql";
import { disconnectedPersonalAccountCleanupSql } from "./model-provider-account.service";
import { settleDataRouterRun$ } from "./data-router-billing.service";
import { processOrgUsageEvents$ } from "./credit-usage.service";

type WebhookCompleteBody = zInfer<typeof webhookCompleteContract.complete.body>;
type TerminalStatus = "completed" | "failed";
type AgentRunOutputErrorResponse =
  ReturnType<typeof badRequestMessage> | ReturnType<typeof notFound>;

interface CompleteAgentRunInput {
  readonly auth: SandboxAuth;
  readonly body: WebhookCompleteBody;
}

export interface TerminalSideEffectsInput {
  readonly kind: "terminal";
  readonly firstTerminalTransition: boolean;
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string | null;
  readonly status: TerminalStatus;
  readonly runSnapshot?: TerminalRunCallbackSnapshot;
  readonly deliveryNotification?: {
    readonly userId: string;
    readonly chatThreadId: string;
    readonly chatEventsAppended: boolean;
  };
}

export interface CancellationRecoverySideEffectsInput {
  readonly kind: "cancellation-recovery";
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string | null;
  readonly chatEventsAppended: boolean;
}

export interface DeliveryFinalizationSideEffectsInput {
  readonly kind: "delivery-finalization";
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly chatEventsAppended: boolean;
}

export type CompleteSideEffectsInput =
  | TerminalSideEffectsInput
  | CancellationRecoverySideEffectsInput
  | DeliveryFinalizationSideEffectsInput;

export type DispatchCompleteSideEffectsInput = CompleteSideEffectsInput & {
  readonly skipChatCallback?: true;
};

interface CompletionSuccessResponse {
  readonly status: 200;
  readonly body: {
    readonly success: true;
    readonly status: TerminalStatus;
  };
  /** Slots the completion transaction released. Terminal completions persist
   * their terminal chat event before scheduling `scheduleReleasedSlotPicks$`. */
  readonly releasedSlots: readonly ReleasedRunSlot[];
  readonly sideEffects?: CompleteSideEffectsInput;
  readonly workflowCompletionEventId?: string | null;
}

type CompletionResponse =
  CompletionSuccessResponse | AgentRunOutputErrorResponse;

interface RunRecord extends AgentRunFailureLogSnapshot {
  readonly id: string;
  readonly cancellationRecoveryCompleted: boolean | null;
  readonly failureReason: RunFailureReasonToken | null;
  readonly orgId: string;
  readonly status: RunStatus;
  readonly userId: string;
  readonly chatThreadId: string | null;
  readonly triggerSource: string | null;
  readonly launchSnapshot: (typeof activeAgentRuns.$inferSelect)["launchSnapshot"];
  readonly runnerHostname: string | null;
  readonly runnerId: string | null;
  readonly runnerHeartbeatGeneration: number | null;
  readonly sandboxStartupPath: string | null;
}

interface InitialCompletionRun extends RunRecord {
  readonly prompt: string;
  readonly lastEventSequence: number | null;
  readonly autonomyBudget: number | null;
}

interface PreparedCompletion {
  readonly status: TerminalStatus;
  readonly result?: RunResult;
  readonly failureReason?: RunFailureReasonToken;
  readonly failureKind?: "missing-outputs" | "reported";
}

/** Whether completion appended active-input events the thread must hear of. */
interface ActiveInputFinalization {
  readonly finalized: boolean;
  readonly chatEventsAppended: boolean;
}

interface CompletionCommit {
  readonly run: RunRecord;
  readonly transitioned: boolean;
  readonly responseStatus: TerminalStatus;
  readonly transitionFailureKind?: PreparedCompletion["failureKind"];
  readonly transitionFailureReason?: RunFailureReasonToken;
  readonly finalization: ActiveInputFinalization;
}

type ReleasedCompletionCommit = CompletionCommit & {
  readonly releasedSlots: readonly ReleasedRunSlot[];
  readonly workflowCompletionEventId?: string | null;
};

const L = logger("webhook:complete");

function logAgentRunCompletionOutcome(
  input: CompleteAgentRunInput,
  commit: CompletionCommit,
): void {
  if (commit.responseStatus === "completed") {
    L.debug("Run completed successfully", { runId: input.body.runId });
    return;
  }
  if (commit.transitionFailureKind === "missing-outputs") {
    L.warn("Run failed because completion outputs were not provided", {
      runId: input.body.runId,
      failureReason: commit.transitionFailureReason,
    });
    return;
  }
  logAgentRunFailure({
    runId: input.body.runId,
    exitCode: input.body.exitCode,
    failureReason: commit.transitionFailureReason,
    run: commit.run,
  });
}

function buildFallbackCompletionRun(params: {
  id: string;
  orgId: string;
  userId: string;
  chatThreadId: string;
  status: RunStatus;
  failureReason: string | null;
  autonomyBudget: InitialCompletionRun["autonomyBudget"];
}): InitialCompletionRun {
  return {
    id: params.id,
    orgId: params.orgId,
    userId: params.userId,
    chatThreadId: params.chatThreadId,
    status: params.status,
    failureReason: params.failureReason,
    cancellationRecoveryCompleted: null,
    triggerSource: "web",
    prompt: "",
    lastEventSequence: null,
    autonomyBudget: params.autonomyBudget,
    launchSnapshot: null,
    modelProvider: null,
    modelProviderCredentialScope: null,
    selectedModel: null,
    modelRuntimeProvider: null,
    modelRuntimeModel: null,
    runnerHostname: null,
    runnerId: null,
    runnerHeartbeatGeneration: null,
    sandboxStartupPath: null,
  };
}

function createInitialCompletionRun(runId: string, userId: string) {
  return computed(async (get): Promise<InitialCompletionRun | null> => {
    const db = get(db$);
    const [run] = await db
      .select({
        id: activeAgentRuns.runId,
        orgId: activeAgentRuns.orgId,
        status: activeAgentRuns.status,
        userId: activeAgentRuns.userId,
        cancellationRecoveryCompleted:
          activeAgentRuns.cancellationRecoveryCompleted,
        chatThreadId: activeAgentRuns.chatThreadId,
        triggerSource: activeAgentRuns.triggerSource,
        prompt: activeAgentRuns.prompt,
        lastEventSequence: activeAgentRuns.lastEventSequence,
        autonomyBudget: activeAgentRuns.autonomyBudget,
        launchSnapshot: activeAgentRuns.launchSnapshot,
        modelProvider: activeAgentRuns.modelProvider,
        modelProviderCredentialScope:
          activeAgentRuns.modelProviderCredentialScope,
        selectedModel: activeAgentRuns.selectedModel,
        modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
        modelRuntimeModel: activeAgentRuns.modelRuntimeModel,
        runnerHostname: activeAgentRuns.runnerHostname,
        runnerId: activeAgentRuns.runnerId,
        runnerHeartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        sandboxStartupPath: activeAgentRuns.sandboxStartupPath,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.userId, userId),
        ),
      )
      .limit(1);
    if (run) {
      return {
        ...run,
        failureReason: null,
        prompt: run.prompt ?? "",
        status: runStatusSchema.parse(run.status ?? "pending"),
      };
    }
    const [terminal] = await db
      .select({
        orgId: chatEvents.orgId,
        userId: chatEvents.userId,
        chatThreadId: chatEvents.chatThreadId,
        eventType: chatEvents.eventType,
        failureReason: chatEvents.failureReason,
        autonomyBudget: chatEvents.autonomyBudget,
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, runId),
          eq(chatEvents.userId, userId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    if (terminal) {
      return buildFallbackCompletionRun({
        id: runId,
        orgId: terminal.orgId,
        userId: terminal.userId,
        chatThreadId: terminal.chatThreadId,
        status:
          terminal.eventType === "run.completed"
            ? "completed"
            : terminal.eventType === "run.cancelled"
              ? "cancelled"
              : "failed",
        failureReason: terminal.failureReason,
        autonomyBudget: terminal.autonomyBudget,
      });
    }
    const [inputEvent] = await db
      .select({
        orgId: chatEvents.orgId,
        userId: chatEvents.userId,
        chatThreadId: chatEvents.chatThreadId,
        autonomyBudget: chatEvents.autonomyBudget,
      })
      .from(chatEvents)
      .where(and(eq(chatEvents.id, runId), eq(chatEvents.userId, userId)))
      .limit(1);
    if (!inputEvent) {
      return null;
    }
    return buildFallbackCompletionRun({
      id: runId,
      orgId: inputEvent.orgId,
      userId: inputEvent.userId,
      chatThreadId: inputEvent.chatThreadId,
      status: "cancelled",
      failureReason: null,
      autonomyBudget: inputEvent.autonomyBudget,
    });
  });
}

function prepareCompletion(
  input: CompleteAgentRunInput,
  result: RunResult | undefined,
): PreparedCompletion {
  if (input.body.exitCode !== 0) {
    return {
      status: "failed",
      result,
      failureReason: normalizeRunFailureReason(input.body.failureReason),
      failureKind: "reported",
    };
  }
  if (!result) {
    return {
      status: "failed",
      failureReason: "unknown",
      failureKind: "missing-outputs",
    };
  }
  return { status: "completed", result };
}

function noActiveInputFinalization(): ActiveInputFinalization {
  return {
    finalized: false,
    chatEventsAppended: false,
  };
}

function completionPublicationRejection(
  decision: string,
): AgentRunOutputErrorResponse {
  if (decision === "not-found") {
    return notFound("Agent run not found");
  }
  if (decision === "mount") {
    return badRequestMessage(
      "Run output does not identify a unique authorized writeback mount",
    );
  }
  if (decision === "native") {
    return badRequestMessage(
      "Native Run output does not match its captured Framework identity",
    );
  }
  if (decision === "type") {
    return badRequestMessage(
      "[PI_H2_TYPE_MISMATCH] Native session type does not match the run launch framework",
    );
  }
  if (decision === "committed") {
    return badRequestMessage(
      "[RUN_OUTPUT_ALREADY_COMMITTED] Final output does not exactly match the committed Run output",
    );
  }
  throw new Error("Run completion output validation failed");
}

function completionPublicationCommit(
  input: CompleteAgentRunInput,
  run: RunRecord,
  output: RunResult | undefined,
  releasedSlots: readonly ReleasedRunSlot[],
): ReleasedCompletionCommit {
  const canTransition = run.status === "pending" || run.status === "running";
  const prepared = canTransition ? prepareCompletion(input, output) : null;
  return {
    run,
    transitioned: canTransition,
    responseStatus:
      prepared?.status ?? (run.status === "completed" ? "completed" : "failed"),
    ...(prepared
      ? {
          transitionFailureKind: prepared.failureKind,
          transitionFailureReason: prepared.failureReason,
        }
      : { transitionFailureReason: run.failureReason ?? undefined }),
    finalization: noActiveInputFinalization(),
    releasedSlots,
  };
}

function completionResponse(
  runId: string,
  commit: ReleasedCompletionCommit,
  dispatchUnattemptedChatCallback: boolean,
  runSnapshot: TerminalRunCallbackSnapshot,
): CompletionResponse {
  let sideEffects: CompleteSideEffectsInput | undefined;
  if (commit.transitioned || dispatchUnattemptedChatCallback) {
    sideEffects = {
      kind: "terminal",
      firstTerminalTransition: commit.transitioned,
      runId,
      orgId: commit.run.orgId,
      userId: commit.run.userId,
      chatThreadId: commit.run.chatThreadId,
      status: commit.responseStatus,
      runSnapshot,
      ...(commit.run.chatThreadId !== null
        ? {
            deliveryNotification: {
              userId: commit.run.userId,
              chatThreadId: commit.run.chatThreadId,
              chatEventsAppended: commit.finalization.chatEventsAppended,
            },
          }
        : {}),
    };
  } else if (
    commit.run.status === "cancelled" &&
    (commit.run.cancellationRecoveryCompleted !== null ||
      commit.finalization.finalized)
  ) {
    sideEffects = {
      kind: "cancellation-recovery",
      runId,
      orgId: commit.run.orgId,
      userId: commit.run.userId,
      chatThreadId: commit.run.chatThreadId,
      chatEventsAppended: commit.finalization.chatEventsAppended,
    };
  } else if (
    commit.finalization.finalized &&
    commit.run.chatThreadId !== null
  ) {
    sideEffects = {
      kind: "delivery-finalization",
      runId,
      orgId: commit.run.orgId,
      userId: commit.run.userId,
      chatThreadId: commit.run.chatThreadId,
      chatEventsAppended: commit.finalization.chatEventsAppended,
    };
  }
  return {
    status: 200,
    body: { success: true, status: commit.responseStatus },
    releasedSlots: commit.releasedSlots,
    workflowCompletionEventId: commit.workflowCompletionEventId,
    ...(sideEffects ? { sideEffects } : {}),
  };
}

function settledRunCompletionResponse(run: RunRecord): CompletionResponse {
  return {
    status: 200,
    body: {
      success: true,
      status: run.status === "completed" ? "completed" : "failed",
    },
    releasedSlots: [],
  };
}

const dispatchTerminalCompleteSideEffects$ = command(
  async (
    { set },
    input: TerminalSideEffectsInput & {
      readonly skipChatCallback?: true;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (input.deliveryNotification?.chatEventsAppended) {
      waitUntil(
        set(
          projectCommittedChatThreadSearch$,
          {
            userId: input.deliveryNotification.userId,
            orgId: input.orgId,
            threadId: input.deliveryNotification.chatThreadId,
          },
          signal,
        ),
      );
      await set(
        publishChatThreadMessageCreated$,
        {
          userId: input.deliveryNotification.userId,
          orgId: input.orgId,
          threadId: input.deliveryNotification.chatThreadId,
        },
        signal,
      );
      signal.throwIfAborted();
    }
    await tapError(
      set(
        dispatchRunCallbacks$,
        {
          runId: input.runId,
          status: input.status,
          skipChatCallback: input.skipChatCallback,
          settleWorkflowAutomation: input.firstTerminalTransition,
          ...(input.runSnapshot ? { runSnapshot: input.runSnapshot } : {}),
        },
        signal,
      ),
      (error) => {
        L.error("Failed to dispatch terminal callbacks", {
          runId: input.runId,
          error,
        });
      },
    );
    signal.throwIfAborted();

    if (input.firstTerminalTransition) {
      await tapError(
        set(
          settleDataRouterRun$,
          {
            runId: input.runId,
            orgId: input.orgId,
            userId: input.userId,
            threadId: input.chatThreadId,
          },
          signal,
        ),
        (error) => {
          L.error("Data Router completion billing failed; no retry scheduled", {
            runId: input.runId,
            error,
          });
        },
      );
      signal.throwIfAborted();
    }

    await set(processOrgUsageEvents$, input.orgId, signal);
    signal.throwIfAborted();

    if (input.chatThreadId !== null) {
      await publishChatThreadUsageChangedSafely({
        userId: input.userId,
        orgId: input.orgId,
        threadId: input.chatThreadId,
      });
      signal.throwIfAborted();
    }
  },
);

export const dispatchCompleteSideEffectsCore$ = command(
  async (
    { set },
    input: DispatchCompleteSideEffectsInput,
    signal: AbortSignal,
  ): Promise<void> => {
    // Both the requesting Run's terminal status and the released chat slot
    // participate in shell approval eligibility, even without appended events.
    const shellOwnerId =
      input.kind === "terminal"
        ? input.deliveryNotification?.userId
        : input.chatThreadId !== null
          ? input.userId
          : undefined;
    if (shellOwnerId !== undefined) {
      await set(
        notifyPhoneUseOwner$,
        { orgId: input.orgId, userId: shellOwnerId },
        signal,
      );
      await publishDesktopShellAuthorizationChangedSafely(shellOwnerId);
      signal.throwIfAborted();
    }
    if (input.kind === "cancellation-recovery") {
      if (input.chatThreadId !== null && input.chatEventsAppended) {
        waitUntil(
          set(
            projectCommittedChatThreadSearch$,
            {
              userId: input.userId,
              orgId: input.orgId,
              threadId: input.chatThreadId,
            },
            signal,
          ),
        );
        await set(
          publishChatThreadMessageCreated$,
          {
            userId: input.userId,
            orgId: input.orgId,
            threadId: input.chatThreadId,
          },
          signal,
        );
        signal.throwIfAborted();
      }
      return;
    }
    if (input.kind === "delivery-finalization") {
      if (input.chatEventsAppended) {
        waitUntil(
          set(
            projectCommittedChatThreadSearch$,
            {
              userId: input.userId,
              orgId: input.orgId,
              threadId: input.chatThreadId,
            },
            signal,
          ),
        );
        await set(
          publishChatThreadMessageCreated$,
          {
            userId: input.userId,
            orgId: input.orgId,
            threadId: input.chatThreadId,
          },
          signal,
        );
        signal.throwIfAborted();
      }
      // Undelivered input stays queued; the released slot's org pick or the
      // cron picks it.
      return;
    }
    await set(dispatchTerminalCompleteSideEffects$, input, signal);
  },
);

/**
 * Expire the run's unconsumed time budget steer after the completion commit;
 * the heartbeat-timeout branch never finalizes input, so it is skipped too.
 */
const expireCommittedRunTimeBudget$ = command(
  async (
    { set },
    runId: string,
    commit: ReleasedCompletionCommit,
    signal: AbortSignal,
  ): Promise<ReleasedCompletionCommit> => {
    if (commit.run.chatThreadId === null || commit.run.status === "timeout") {
      return commit;
    }
    const expired = await set(
      expireRunTimeBudgetInput$,
      { runId, chatThreadId: commit.run.chatThreadId },
      signal,
    );
    return expired
      ? {
          ...commit,
          finalization: { finalized: true, chatEventsAppended: true },
        }
      : commit;
  },
);

function recordWebhookCompletionSnapshot(
  input: CompleteAgentRunInput,
  commit: CompletionCommit,
  startedAt: Date | null,
): void {
  if (!commit.transitioned) {
    return;
  }
  const { run } = commit;
  recordRunCompletionSnapshot(
    {
      runId: run.id,
      userId: run.userId,
      orgId: run.orgId,
      chatThreadId: run.chatThreadId,
      status: commit.responseStatus,
      failureReason: commit.transitionFailureReason ?? null,
      sessionId: input.body.completion?.cliAgentSessionId ?? null,
      framework: run.launchSnapshot?.framework ?? null,
      triggerSource: run.triggerSource,
      modelProvider: run.modelProvider,
      modelRuntimeProvider: run.modelRuntimeProvider,
      modelRuntimeModel: run.modelRuntimeModel,
      selectedModel: run.selectedModel,
      runnerHostname: run.runnerHostname,
      runnerId: run.runnerId,
      runnerHeartbeatGeneration: run.runnerHeartbeatGeneration,
      sandboxStartupPath: run.sandboxStartupPath,
      startedAt,
    },
    nowDate(),
  );
}

/** Record terminal-transition metrics and duplicate completion diagnostics. */
function recordCompletionCommitOutcome(
  input: CompleteAgentRunInput,
  commit: ReleasedCompletionCommit,
): void {
  if (commit.transitioned) {
    const terminalCommittedAt = now();
    const terminalCommittedAtIso = new Date(terminalCommittedAt).toISOString();
    recordSandboxOperation({
      sandboxType: "runner",
      actionType: "run_terminal_transition_committed",
      durationMs: 0,
      success: true,
      runId: input.body.runId,
      timestamp: terminalCommittedAtIso,
    });
    logAgentRunCompletionOutcome(input, commit);
  } else if (
    commit.run.status === "completed" ||
    commit.run.status === "failed"
  ) {
    L.debug("Processed duplicate completion for terminal run", {
      runId: input.body.runId,
      status: commit.run.status,
      activeInputFinalized: commit.finalization.finalized,
    });
  }
}

/** A retried completion only dispatches terminal chat work if no terminal event landed yet. */
function createTerminalChatEventExists(runId: string) {
  return computed(async (get): Promise<boolean> => {
    const db = get(db$);
    const [marker] = await db
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, runId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    return marker !== undefined;
  });
}

function buildCompletionRunSnapshot(
  initialRun: InitialCompletionRun,
  commit: ReleasedCompletionCommit,
  input: CompleteAgentRunInput,
): TerminalRunCallbackSnapshot {
  const resolvedLastEventSequence =
    input.body.lastEventSequence === undefined
      ? initialRun.lastEventSequence
      : Math.max(
          initialRun.lastEventSequence ?? -1,
          input.body.lastEventSequence,
        );
  return {
    chatThreadId: commit.run.chatThreadId,
    triggerSource: commit.run.triggerSource,
    orgId: commit.run.orgId,
    userId: commit.run.userId,
    prompt: initialRun.prompt,
    status: commit.transitioned ? commit.responseStatus : commit.run.status,
    failureReason: commit.transitionFailureReason ?? commit.run.failureReason,
    modelProvider: commit.run.modelProvider,
    modelRuntimeProvider: commit.run.modelRuntimeProvider,
    selectedModel: commit.run.selectedModel,
    lastEventSequence: resolvedLastEventSequence,
    autonomyBudget: initialRun.autonomyBudget,
    completedAt: nowDate(),
  };
}

/** One validated completion request owns this graph and its lazy post-commit read. */
export function createAgentRunCompletion(runId: string, userId: string) {
  const initialRun$ = createInitialCompletionRun(runId, userId);
  const terminalChatEventExists$ = createTerminalChatEventExists(runId);
  const complete$ = command(
    async (
      { get, set },
      input: CompleteAgentRunInput,
      signal: AbortSignal,
    ): Promise<CompletionResponse> => {
      const db = set(writeDb$);
      const initialRun = await get(initialRun$);
      signal.throwIfAborted();
      if (!initialRun) {
        return notFound("Agent run not found");
      }
      if (initialRun.status === "timeout") {
        return settledRunCompletionResponse(initialRun);
      }
      let expectedChatThreadId = initialRun.chatThreadId;
      let commit: ReleasedCompletionCommit;
      while (true) {
        const plan = completionPublicationPlan({
          body: input.body,
          userId: input.auth.userId,
          orgId: input.auth.orgId,
          expectedChatThreadId,
          at: nowDate(),
          environment: env("ENV"),
        });
        const result = await (async () => {
          const rows = await db
            .with(...plan.ctes)
            .select(plan.fields)
            .from(plan.from);
          const row = rows[0];
          if (!row) {
            return { kind: "not-found" } as const;
          }
          if (row.decision === "retry") {
            return {
              kind: "retry",
              chatThreadId: row.run.chatThreadId,
            } as const;
          }
          if (row.decision !== "ready") {
            return {
              kind: "response",
              response: completionPublicationRejection(row.decision),
            } as const;
          }
          const releasedSlots =
            row.releasedRunId === null || row.releasedOrgId === null
              ? []
              : [{ runId: row.releasedRunId, orgId: row.releasedOrgId }];
          const committed = completionPublicationCommit(
            input,
            row.run,
            row.outputResult ?? undefined,
            releasedSlots,
          );
          recordWebhookCompletionSnapshot(input, committed, row.run.startedAt);
          // Credential collection needs a fresh post-publication snapshot.
          // Completed/failed retries repair a previously failed collection too.
          if (
            committed.transitioned ||
            row.run.status === "completed" ||
            row.run.status === "failed"
          ) {
            for (const statement of disconnectedPersonalAccountCleanupSql([
              {
                orgId: row.run.orgId,
                userId: row.run.userId,
                modelProviderId: row.cleanupModelProviderId,
              },
            ])) {
              await db.execute(statement);
            }
          }
          return {
            kind: "committed",
            commit: {
              ...committed,
              workflowCompletionEventId: row.workflowCompletionEventId,
            },
          } as const;
        })();
        signal.throwIfAborted();
        if (result.kind === "retry") {
          expectedChatThreadId = result.chatThreadId;
          continue;
        }
        if (result.kind === "not-found") {
          return settledRunCompletionResponse(initialRun);
        }
        if (result.kind === "response") {
          return result.response;
        }
        commit = result.commit;
        break;
      }

      commit = await set(
        expireCommittedRunTimeBudget$,
        input.body.runId,
        commit,
        signal,
      );

      recordCompletionCommitOutcome(input, commit);
      const dispatchUnattemptedChatCallback =
        !commit.transitioned &&
        commit.run.chatThreadId !== null &&
        (commit.run.status === "completed" || commit.run.status === "failed") &&
        !(await get(terminalChatEventExists$));
      signal.throwIfAborted();
      return completionResponse(
        input.body.runId,
        commit,
        dispatchUnattemptedChatCallback,
        buildCompletionRunSnapshot(initialRun, commit, input),
      );
    },
  );
  return { complete$ };
}
