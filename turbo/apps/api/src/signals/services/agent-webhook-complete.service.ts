import { requestIO } from "../context/request-io";
import { publishGetStartedTaskRefresh$ } from "./get-started-task-facts.service";
import type { RunActivitySnapshot } from "@okouai/db/jsonb-contracts/run-activity";
import type { RunActivity } from "@okouai/api-contracts/validators/run-diagnostics";
import { publishCommittedChatThreadEvents$ } from "./chat-event-publication.service";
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
import { nowDate } from "../../lib/time";
import type { SandboxAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import { publishDesktopShellAuthorizationChangedSafely$ } from "../external/realtime";
import { recordRunCompletionSnapshot } from "./run-context-snapshot.service";
import { settle, tapError } from "../utils";
import { CHAT_RUN_TRANSIENT_ERROR_MESSAGE } from "@okouai/api-contracts/contracts/errors";
import { expireRunTimeBudgetInput$ } from "./active-input-delivery.service";
import { dispatchRunCallbacks$ } from "./agent-run-callback.service";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";
import {
  logAgentRunFailure,
  type AgentRunFailureLogSnapshot,
} from "./agent-run-failure-log.service";
import type { ReleasedRunSlot } from "./agent-run-terminal-transition.service";
import {
  isExternalDeliveryContextType,
  publicChatFailureReason,
} from "./run-terminal-chat";
import { formatRunErrorForRunOwner$ } from "./run-error-format.service";
import { completionPublicationPlan } from "./agent-run-completion-sql";
import {
  processOrgUsageEvents$,
  publishVisibleChatUsage$,
} from "./credit-usage.service";
import { settleLegacyDataRouterRun$ } from "./data-router-billing.service";
import type { MemoryWarmSource } from "./member-memory";
import {
  CODEX_ACCOUNT_TYPE,
  refreshCodexAccountOnDemand$,
} from "./codex-token-refresh.service";
import { disconnectedPersonalAccountCleanupSql } from "./model-provider-account.service";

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
  readonly codexInvalidCredentialsAccountId?: string;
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

export interface CompletionSuccessResponse {
  readonly status: 200;
  readonly body: {
    readonly success: true;
    readonly status: TerminalStatus;
    readonly provisionalActivity?: RunActivity;
  };
  /** Slots the completion transaction released. Terminal completions persist
   * their terminal chat event before scheduling `scheduleReleasedSlotPicks$`. */
  readonly releasedSlots: readonly ReleasedRunSlot[];
  readonly sideEffects?: CompleteSideEffectsInput;
  readonly memoryWarmSource?: MemoryWarmSource;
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
  readonly modelProviderId: string | null;
  readonly runnerHostname: string | null;
  readonly runnerId: string | null;
  readonly runnerHeartbeatGeneration: number | null;
  readonly sandboxStartupPath: string | null;
}

interface InitialCompletionRun extends RunRecord {
  readonly contextType: typeof chatEvents.$inferSelect.contextType;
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
  readonly terminalEvent?: TerminalRunCallbackSnapshot["terminalEvent"];
  readonly provisionalActivity?: RunActivity;
  readonly releasedSlots: readonly ReleasedRunSlot[];
  readonly memoryWarmSource?: MemoryWarmSource;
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

function createInitialCompletionRun(runId: string, userId: string) {
  return computed(async (get): Promise<InitialCompletionRun | null> => {
    const db = get(db$);
    const [run] = await db
      .select({
        id: activeAgentRuns.runId,
        contextType: chatEvents.contextType,
        orgId: activeAgentRuns.orgId,
        status: activeAgentRuns.status,
        userId: activeAgentRuns.userId,
        cancellationRecoveryCompleted:
          activeAgentRuns.cancellationRecoveryCompleted,
        chatThreadId: activeAgentRuns.chatThreadId,
        triggerSource: activeAgentRuns.triggerSource,
        autonomyBudget: activeAgentRuns.autonomyBudget,
        launchSnapshot: activeAgentRuns.launchSnapshot,
        modelProvider: activeAgentRuns.modelProvider,
        modelProviderId: activeAgentRuns.modelProviderId,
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
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
        ),
      )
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
        status: runStatusSchema.parse(run.status ?? "pending"),
      };
    }
    return null;
  });
}

/** Read only after the active row is absent. A caller may have read an
 * active snapshot just before another completion committed its marker. */
function createTerminalCompletionStatus(runId: string, userId: string) {
  return computed(async (get): Promise<TerminalStatus | undefined> => {
    const [terminal] = await get(db$)
      .select({ eventType: chatEvents.eventType })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, runId),
          eq(chatEvents.userId, userId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    if (!terminal) {
      return undefined;
    }
    return terminal.eventType === "run.completed" ? "completed" : "failed";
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

const COMPLETION_BAD_REQUEST_MESSAGES: Readonly<
  Partial<Record<string, string>>
> = Object.freeze({
  mount: "Run output does not identify a unique authorized writeback mount",
});

function completionPublicationRejection(
  decision: string,
): AgentRunOutputErrorResponse {
  if (decision === "not-found") {
    return notFound("Agent run not found");
  }
  const message = Object.hasOwn(COMPLETION_BAD_REQUEST_MESSAGES, decision)
    ? COMPLETION_BAD_REQUEST_MESSAGES[decision]
    : undefined;
  if (message !== undefined) {
    return badRequestMessage(message);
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
    finalization: { finalized: false, chatEventsAppended: false },
    releasedSlots,
  };
}

// Hand the Guest its own bounded panel for the optional follow-up. No
// provisional state needs to survive in the terminal row.
function provisionalActivity(
  auth: SandboxAuth,
  commit: CompletionCommit,
  prior: RunActivitySnapshot | null | undefined,
): RunActivity | undefined {
  if (
    !commit.transitioned ||
    commit.run.orgId !== auth.orgId ||
    commit.run.chatThreadId !== auth.threadId ||
    prior?.runId !== auth.runId
  ) {
    return;
  }
  return { panel: prior.panel, subagents: prior.subagents };
}

function completionResponse(
  runId: string,
  commit: ReleasedCompletionCommit,
  runSnapshot: TerminalRunCallbackSnapshot,
): CompletionResponse {
  let sideEffects: CompleteSideEffectsInput | undefined;
  if (commit.transitioned) {
    const codexInvalidCredentialsAccountId =
      commit.responseStatus === "failed" &&
      commit.transitionFailureReason === "invalid_credentials" &&
      commit.run.modelProvider === CODEX_ACCOUNT_TYPE &&
      commit.run.modelProviderCredentialScope === "member" &&
      commit.run.modelProviderId !== null
        ? commit.run.modelProviderId
        : undefined;
    sideEffects = {
      kind: "terminal",
      firstTerminalTransition: commit.transitioned,
      runId,
      orgId: commit.run.orgId,
      userId: commit.run.userId,
      chatThreadId: commit.run.chatThreadId,
      status: commit.responseStatus,
      ...(codexInvalidCredentialsAccountId !== undefined
        ? { codexInvalidCredentialsAccountId }
        : {}),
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
    body: {
      success: true,
      status: commit.responseStatus,
      ...(commit.provisionalActivity
        ? { provisionalActivity: commit.provisionalActivity }
        : {}),
    },
    releasedSlots: commit.releasedSlots,
    memoryWarmSource: commit.memoryWarmSource,
    ...(sideEffects ? { sideEffects } : {}),
  };
}

function settledRunCompletionResponse(
  status: RunStatus | undefined,
): CompletionResponse {
  return {
    status: 200,
    body: {
      success: true,
      status: status === "completed" ? "completed" : "failed",
    },
    releasedSlots: [],
  };
}

export const reconcileTerminalRunBilling$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string | null;
      readonly settleDataRouter: boolean;
      readonly dataRouterFailureMessage: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (args.settleDataRouter) {
      await tapError(
        set(
          settleLegacyDataRouterRun$,
          {
            runId: args.runId,
            orgId: args.orgId,
            userId: args.userId,
            threadId: args.chatThreadId,
          },
          signal,
        ),
        (error) => {
          L.error(args.dataRouterFailureMessage, {
            runId: args.runId,
            error,
          });
        },
      );
      signal.throwIfAborted();
    }
    await set(processOrgUsageEvents$, args.orgId, signal);
    signal.throwIfAborted();
    if (args.chatThreadId !== null) {
      await set(
        publishVisibleChatUsage$,
        args.orgId,
        [{ userId: args.userId, threadId: args.chatThreadId }],
        signal,
      );
      signal.throwIfAborted();
    }
  },
);

const dispatchTerminalCompleteSideEffects$ = command(
  async (
    { set },
    input: TerminalSideEffectsInput & {
      readonly skipChatCallback?: true;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (input.deliveryNotification?.chatEventsAppended) {
      await set(
        publishCommittedChatThreadEvents$,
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

    await set(
      reconcileTerminalRunBilling$,
      {
        runId: input.runId,
        orgId: input.orgId,
        userId: input.userId,
        chatThreadId: input.chatThreadId,
        settleDataRouter: input.firstTerminalTransition,
        dataRouterFailureMessage:
          "Data Router completion billing failed; no retry scheduled",
      },
      signal,
    );
    if (input.codexInvalidCredentialsAccountId !== undefined) {
      signal.throwIfAborted();
      await tapError(
        set(
          refreshCodexAccountOnDemand$,
          {
            orgId: input.orgId,
            userId: input.userId,
            accountId: input.codexInvalidCredentialsAccountId,
            featureSwitchContext: {},
          },
          signal,
        ),
        (error) => {
          L.warn(
            "Failed to reconcile Codex OAuth token after invalid_credentials",
            {
              runId: input.runId,
              accountId: input.codexInvalidCredentialsAccountId,
              error,
            },
          );
        },
      );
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
    // participate in authorization card eligibility, even without appended events.
    const approvalOwner =
      input.kind === "terminal"
        ? input.deliveryNotification
        : input.chatThreadId !== null
          ? input
          : undefined;
    if (approvalOwner) {
      await set(publishDesktopShellAuthorizationChangedSafely$, {
        userId: approvalOwner.userId,
        orgId: input.orgId,
      });
      signal.throwIfAborted();
    }
    if (
      input.kind === "cancellation-recovery" ||
      input.kind === "delivery-finalization"
    ) {
      if (input.chatThreadId !== null && input.chatEventsAppended) {
        await set(
          publishCommittedChatThreadEvents$,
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
  commit: CompletionCommit,
  startedAt: Date | null,
): void {
  if (!commit.transitioned) {
    return;
  }
  const { run } = commit;
  recordRunCompletionSnapshot(
    {
      debugRun:
        run.launchSnapshot?.schemaVersion === 5 &&
        run.launchSnapshot.debugRun === true,
      runId: run.id,
      userId: run.userId,
      orgId: run.orgId,
      chatThreadId: run.chatThreadId,
      status: commit.responseStatus,
      failureReason: commit.transitionFailureReason ?? null,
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

function recordCompletionCommitOutcome(
  input: CompleteAgentRunInput,
  commit: ReleasedCompletionCommit,
): void {
  if (!commit.transitioned) {
    return;
  }
  logAgentRunCompletionOutcome(input, commit);
}

function buildCompletionRunSnapshot(
  initialRun: InitialCompletionRun,
  commit: ReleasedCompletionCommit,
  input: CompleteAgentRunInput,
): TerminalRunCallbackSnapshot {
  return {
    chatThreadId: commit.run.chatThreadId,
    triggerSource: commit.run.triggerSource,
    orgId: commit.run.orgId,
    userId: commit.run.userId,
    status: commit.transitioned ? commit.responseStatus : commit.run.status,
    failureReason: commit.transitionFailureReason ?? commit.run.failureReason,
    modelProvider: commit.run.modelProvider,
    modelRuntimeProvider: commit.run.modelRuntimeProvider,
    selectedModel: commit.run.selectedModel,
    // The Runner reports the last event sequence it delivered.
    lastEventSequence: input.body.lastEventSequence ?? null,
    titleOnCompletion:
      commit.run.launchSnapshot?.schemaVersion === 5 &&
      commit.run.launchSnapshot.titleOnCompletion === true,
    autonomyBudget: initialRun.autonomyBudget,
    terminalEvent: commit.terminalEvent,
    completedAt: nowDate(),
  };
}

// Resolve public error text before taking the active-row lock. A failing
// presentation lookup must not turn a terminal Run into a stuck active slot.
const prepareTerminalFailure$ = command(
  async (
    { set },
    input: CompleteAgentRunInput,
    run: InitialCompletionRun,
    signal: AbortSignal,
  ) => {
    const { failureReason } = prepareCompletion(input, input.body.completion);
    if (!failureReason) {
      return undefined;
    }
    const reason = publicChatFailureReason({ ...run, failureReason });
    const formatted = await settle(
      set(
        formatRunErrorForRunOwner$,
        {
          externalSurface: isExternalDeliveryContextType(run.contextType),
          runSnapshot: { ...run, status: "failed", failureReason },
        },
        signal,
      ),
      signal,
    );
    if (!formatted.ok) {
      L.warn("Could not format the terminal Run error", { runId: run.id });
    }
    return {
      reason,
      message: formatted.ok
        ? formatted.value
        : CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
    };
  },
);

/** One validated completion request owns this graph. */
export function createAgentRunCompletion(runId: string, userId: string) {
  const initialRun$ = createInitialCompletionRun(runId, userId);
  const terminalStatus$ = createTerminalCompletionStatus(runId, userId);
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
        const terminal = await get(terminalStatus$);
        signal.throwIfAborted();
        return settledRunCompletionResponse(terminal);
      }
      if (initialRun.status === "timeout") {
        return settledRunCompletionResponse(initialRun.status);
      }
      const { body } = input;
      const failure = await set(
        prepareTerminalFailure$,
        input,
        initialRun,
        signal,
      );
      signal.throwIfAborted();
      let expectedChatThreadId = initialRun.chatThreadId;
      let commit: ReleasedCompletionCommit;
      while (true) {
        const plan = completionPublicationPlan({
          body,
          userId: input.auth.userId,
          orgId: input.auth.orgId,
          expectedChatThreadId,
          contextType: initialRun.contextType,
          failure,
          at: nowDate(),
          environment: env("ENV"),
        });
        const [row] = await db
          .with(...plan.ctes)
          .select(plan.fields)
          .from(plan.from);
        signal.throwIfAborted();
        if (!row) {
          const winner = await get(terminalStatus$);
          signal.throwIfAborted();
          return settledRunCompletionResponse(winner ?? initialRun.status);
        }
        if (row.decision === "retry") {
          expectedChatThreadId = row.run.chatThreadId;
          continue;
        }
        if (row.decision !== "ready") {
          return completionPublicationRejection(row.decision);
        }
        const releasedSlots =
          row.releasedRunId === null || row.releasedOrgId === null
            ? []
            : [{ runId: row.releasedRunId, orgId: row.releasedOrgId }];
        // An active Run has no failure reason; cancellation clears it.
        const committed = completionPublicationCommit(
          input,
          { ...row.run, failureReason: null },
          row.outputResult ?? undefined,
          releasedSlots,
        );
        recordWebhookCompletionSnapshot(committed, row.run.startedAt);
        if (row.progressEventId) {
          requestIO().join(
            set(publishGetStartedTaskRefresh$, row.progressEventId, signal),
          );
        }
        // Credential collection needs a fresh post-publication snapshot.
        if (committed.transitioned) {
          for (const statement of disconnectedPersonalAccountCleanupSql([
            {
              orgId: row.run.orgId,
              userId: row.run.userId,
              modelProviderId: row.run.modelProviderId,
            },
          ])) {
            await db.execute(statement);
          }
          signal.throwIfAborted();
        }
        commit = {
          ...committed,
          terminalEvent:
            plan.marker && row.terminalSeqId !== null
              ? { ...plan.marker, seqId: row.terminalSeqId }
              : null,
          provisionalActivity: provisionalActivity(
            input.auth,
            committed,
            row.provisionalActivity,
          ),
          memoryWarmSource:
            row.memoryChanged && row.runnerGroup && row.run.runnerHostname
              ? {
                  runId: row.run.id,
                  userId: row.run.userId,
                  orgId: row.run.orgId,
                  runnerGroup: row.runnerGroup,
                  runnerHostname: row.run.runnerHostname,
                }
              : undefined,
        };
        break;
      }

      commit = await set(
        expireCommittedRunTimeBudget$,
        input.body.runId,
        commit,
        signal,
      );

      recordCompletionCommitOutcome(input, commit);
      return completionResponse(
        input.body.runId,
        commit,
        buildCompletionRunSnapshot(initialRun, commit, input),
      );
    },
  );
  return { complete$ };
}
