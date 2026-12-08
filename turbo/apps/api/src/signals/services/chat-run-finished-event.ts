import type { ChatRunFinishedRunStatus } from "@okouai/api-contracts/contracts/workflows";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";

export interface ChatRunFinishedEvent {
  readonly chatThreadId: string;
  readonly runId: string;
  readonly runStatus: ChatRunFinishedRunStatus;
  readonly failureReason: RunFailureReasonToken | null;
  readonly lastResultText: string | null;
  readonly sourceThreadTitle: string | null;
  /** Optional already-loaded autonomy budget from the source run. */
  readonly sourceAutonomyBudget?: number | null;
}
