import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRunCallbacks } from "@okouai/db/schema/agent-run-callback";
import { and, eq, inArray, sql } from "drizzle-orm";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { command } from "ccstate";

import { db$ } from "../external/db";
import { isAbortError, settleIncludingAbort } from "../utils";

type RunOutputPhase =
  | "preparation"
  | "chat_event_append"
  | "run_materialization"
  | "first_assistant_metric";

interface RunOutputFailureFields {
  readonly outputPhase: RunOutputPhase;
  readonly outputPhaseElapsedMs?: number;
  readonly outputAttemptElapsedMs?: number;
}

function boundedElapsed(
  startedAt: number,
  endedAt: number,
): number | undefined {
  const elapsed = endedAt - startedAt;
  // Operation elapsed includes scheduling and execution, not just lock wait.
  return Number.isFinite(elapsed) && elapsed >= 0
    ? Math.min(60_000, Math.round(elapsed))
    : undefined;
}

/** One required-output invocation owns this receipt, never a store or error. */
export class RunOutputDiagnostics {
  private timing:
    | {
        phase: RunOutputPhase;
        phaseStartedAt: number;
        attemptStartedAt: number;
      }
    | undefined;
  private failure:
    | { readonly error: unknown; readonly fields: RunOutputFailureFields }
    | undefined;

  startAttempt(phase: RunOutputPhase): void {
    const startedAt = performance.now();
    this.failure = undefined;
    this.timing = {
      phase,
      phaseStartedAt: startedAt,
      attemptStartedAt: startedAt,
    };
  }

  enter(phase: RunOutputPhase): void {
    if (this.timing) {
      this.timing.phase = phase;
      this.timing.phaseStartedAt = performance.now();
    }
  }

  recordFailure(error: unknown): void {
    if (isAbortError(error) || (this.failure && this.failure.error !== error)) {
      // Rollback can replace a body error. Its provenance is unavailable.
      this.clear();
    } else if (!this.failure && this.timing) {
      const endedAt = performance.now();
      this.failure = {
        error,
        fields: {
          outputPhase: this.timing.phase,
          outputPhaseElapsedMs: boundedElapsed(
            this.timing.phaseStartedAt,
            endedAt,
          ),
          outputAttemptElapsedMs: boundedElapsed(
            this.timing.attemptStartedAt,
            endedAt,
          ),
        },
      };
    }
  }

  takeFailure(error: unknown): RunOutputFailureFields | undefined {
    const fields =
      this.failure && this.failure.error === error
        ? this.failure.fields
        : undefined;
    this.clear();
    return fields;
  }

  clear(): void {
    this.timing = undefined;
    this.failure = undefined;
  }
}

async function observeOutputFailure<T>(
  operation: Promise<T>,
  diagnostics: RunOutputDiagnostics | undefined,
): Promise<T> {
  if (!diagnostics) {
    return await operation;
  }
  // Freeze the original rejection before the transaction driver rolls back.
  // Cancellation is observed only to release diagnostics, then rethrown intact.
  const result = await settleIncludingAbort(operation);
  if (!result.ok) {
    diagnostics.recordFailure(result.error);
    throw result.error;
  }
  return result.value;
}

interface Owner {
  readonly userId: string;
  readonly orgId: string;
}

export class AgentEventRunNotFoundError extends Error {
  constructor(runId: string) {
    super(`Run ${runId} is missing during output materialization`);
    this.name = "AgentEventRunNotFoundError";
  }
}

class RunContentOwnershipChangedError extends Error {
  constructor(message = "Prepared run content ownership no longer matches") {
    super(message);
  }
}

export interface RunTypingDelivery {
  readonly telegram: boolean;
  readonly agentPhone: boolean;
}

const TELEGRAM_TYPING = 1;
const AGENT_PHONE_TYPING = 2;

export interface RunContentOwnership {
  readonly userId: string;
  readonly orgId: string;
  readonly triggerSource: string | null;
  readonly typingDelivery: RunTypingDelivery;
  readonly thread: {
    readonly chatThreadId: string;
    readonly userId: string;
  } | null;
}

export interface PreparedRunOutputOwnership {
  readonly ownership: RunContentOwnership;
  readonly modelProvider: string | null;
  readonly debugRun: boolean | null;
}

/** Preserve timeout disposition before potentially remote history preparation.
 * One primary-key run read (left-joining active_agent_runs for debug_run), then
 * the thread owner only when the batch carries assistant messages, outside any
 * transaction. The append holds no run lock, so a timeout committed after this
 * read may still admit one batch.
 */
export const prepareRunOutputOwnership$ = command(
  (
    { get },
    runId: string,
    diagnostics?: RunOutputDiagnostics,
    options?: { readonly includeThread?: boolean },
  ): Promise<PreparedRunOutputOwnership | undefined> => {
    const db = get(db$);
    const includeThread = options?.includeThread ?? true;
    return (async () => {
      return await observeOutputFailure(
        (async () => {
          // Probe callback metadata once as part of the run lookup. The
          // consumers still validate targets and current delivery state.
          const typingDelivery = db
            .select({
              channels: sql`coalesce(bit_or(
                (case when ${agentRunCallbacks.internalKind} = 'telegram:chat'
                    or (${agentRunCallbacks.internalKind} = 'chat'
                      and ${agentRunCallbacks.payload} ? 'telegramDelivery')
                  then ${TELEGRAM_TYPING}::int else 0 end)
                |
                (case when ${agentRunCallbacks.internalKind} = 'agentphone:chat'
                    or (${agentRunCallbacks.internalKind} = 'chat'
                      and ${agentRunCallbacks.payload} ? 'agentphoneDelivery')
                  then ${AGENT_PHONE_TYPING}::int else 0 end)
              ), 0)`.mapWith(pgIntegerDecoder),
            })
            .from(agentRunCallbacks)
            .where(
              and(
                eq(agentRunCallbacks.runId, agentRuns.id),
                eq(agentRunCallbacks.status, "pending"),
                inArray(agentRunCallbacks.internalKind, [
                  "chat",
                  "telegram:chat",
                  "agentphone:chat",
                ]),
              ),
            );
          const [run] = await db
            .select({
              status: agentRuns.status,
              modelProvider: agentRuns.modelProvider,
              userId: agentRuns.userId,
              orgId: agentRuns.orgId,
              chatThreadId: agentRuns.chatThreadId,
              triggerSource: agentRuns.triggerSource,
              typingChannels: sql`(${typingDelivery})`.mapWith(
                pgIntegerDecoder,
              ),
              debugRun: activeAgentRuns.debugRun,
            })
            .from(agentRuns)
            .leftJoin(activeAgentRuns, eq(activeAgentRuns.runId, agentRuns.id))
            .where(eq(agentRuns.id, runId));
          if (!run) {
            throw new AgentEventRunNotFoundError(runId);
          }
          if (run.status === "timeout") {
            return undefined;
          }
          const [thread] =
            includeThread && run.chatThreadId
              ? await db
                  .select({
                    chatThreadId: chatThreads.id,
                    userId: chatThreads.userId,
                  })
                  .from(chatThreads)
                  .where(eq(chatThreads.id, run.chatThreadId))
              : [];
          if (includeThread && run.chatThreadId && !thread) {
            throw new RunContentOwnershipChangedError();
          }
          return {
            ownership: Object.freeze({
              userId: run.userId,
              orgId: run.orgId,
              triggerSource: run.triggerSource,
              typingDelivery: Object.freeze({
                telegram: (run.typingChannels & TELEGRAM_TYPING) !== 0,
                agentPhone: (run.typingChannels & AGENT_PHONE_TYPING) !== 0,
              }),
              thread: thread ? Object.freeze(thread) : null,
            }),
            modelProvider: run.modelProvider,
            debugRun: run.debugRun ?? null,
          };
        })(),
        diagnostics,
      );
    })();
  },
);

/** The sandbox token's user and organization must own the prepared run. */
export function assertRunOutputOwner(
  ownership: RunContentOwnership,
  owner: Owner,
): void {
  if (ownership.userId !== owner.userId || ownership.orgId !== owner.orgId) {
    throw new RunContentOwnershipChangedError();
  }
}
