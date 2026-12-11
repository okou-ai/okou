import { elapsedSinceApiStartMs } from "@okouai/api-contracts/contracts/api-start-time";

import { recordSandboxOperation } from "../external/sandbox-op-log";

/** The real admitted Run remains the first-assistant-event start edge. */
export function recordThreadRunActivationMarkers(
  run: { readonly runId: string },
  apiStartedAt: number,
): void {
  recordFirstAssistantEventEligibility({ runId: run.runId, apiStartedAt });
}

export function recordFirstAssistantEventEligibility(args: {
  readonly runId: string;
  readonly apiStartedAt: number;
}): void {
  recordSandboxOperation({
    sandboxType: "runner",
    actionType: "first_assistant_message_eligible",
    durationMs: 0,
    success: true,
    runId: args.runId,
    timestamp: new Date(args.apiStartedAt).toISOString(),
  });
}

export function recordFirstAssistantEventAcknowledgementMetric(args: {
  readonly runId: string;
  readonly apiStartedAt: number;
  readonly acknowledgedAt: number;
}): void {
  const durationMs = elapsedSinceApiStartMs(
    args.apiStartedAt,
    args.acknowledgedAt,
  );
  if (durationMs === undefined) {
    return;
  }

  recordSandboxOperation({
    sandboxType: "runner",
    actionType: "api_to_first_assistant_message",
    durationMs,
    success: true,
    runId: args.runId,
    timestamp: new Date(args.acknowledgedAt).toISOString(),
  });
}
