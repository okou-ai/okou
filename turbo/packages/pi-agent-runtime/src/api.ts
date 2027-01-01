import type {
  PiPreheatedAgentsFile,
  PiPreheatedResourceSnapshot,
  PiPreheatedSkill,
  PiSessionInspection,
  PiSubagentApiEvent,
  PiSubagentToolExecutionEndEvent,
  RunPiSubagentApiArgs,
} from "./api-types";
import { UnsupportedPiSessionVersionError } from "./errors";
import type {
  PiPreparationObservation,
  PiPreparationObserver,
} from "./preparation-timing";
import {
  measurePiPreparation,
  measurePiPreparationSync,
  startPiPreparationObservation,
} from "./preparation-timing";
import { MemoryPiSession } from "./session-memory";
import { runPiSubagent as runNativePiSubagent } from "./subagent";
export {
  measurePiPreparation,
  measurePiPreparationSync,
  startPiPreparationObservation,
  UnsupportedPiSessionVersionError,
};
export type {
  PiPreheatedAgentsFile,
  PiPreheatedResourceSnapshot,
  PiPreheatedSkill,
  PiPreparationObservation,
  PiPreparationObserver,
  PiSessionInspection,
  PiSubagentApiEvent,
  PiSubagentToolExecutionEndEvent,
  RunPiSubagentApiArgs,
};

/** Run one child Pi subagent through a declaration-isolated API boundary. */
export async function runPiSubagent(
  args: RunPiSubagentApiArgs,
  signal: AbortSignal,
): Promise<void> {
  await runNativePiSubagent(
    {
      ...args,
      onEvent(event) {
        if (event.type === "tool_execution_end") {
          args.onEvent({
            type: "tool_execution_end",
            toolName: event.toolName,
            isError: event.isError,
          });
          return;
        }
        args.onEvent({ type: "other", rawType: event.type });
      },
    },
    signal,
  );
}

/** Create the canonical empty native Pi history for a new sandbox launch. */
export function createPiSessionJsonl(args: {
  readonly cwd: string;
  readonly sessionId: string;
  readonly timestamp: string;
}): string {
  return MemoryPiSession.create({
    cwd: args.cwd,
    id: args.sessionId,
    timestamp: args.timestamp,
  }).toJsonl();
}

/** Inspect one native Pi JSONL session through a stable structural result. */
export function inspectPiSessionJsonl(jsonl: string): PiSessionInspection {
  const session = MemoryPiSession.fromJsonl(jsonl);
  return {
    sessionId: session.getSessionId(),
    messageCount: session.buildSessionContext().messages.length,
    hasPendingToolCalls: session.hasPendingToolCalls(),
    pendingToolIds: session.pendingToolIds(),
    isSettledHistory: session.isSettledHistory(),
  };
}
