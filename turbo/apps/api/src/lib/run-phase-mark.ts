import type { RunPhaseMark } from "@okouai/api-contracts/contracts/run-phase-timing";

import { getDatasetName, ingestAxiomDirect } from "../signals/external/axiom";
import { writeNativeTelemetry } from "./log";
import { currentRequestRuntime } from "./request-runtime";

export async function recordRunPhaseMark(
  identity: {
    readonly runId: string;
    readonly userId: string;
    readonly orgId: string;
  },
  mark: RunPhaseMark | { readonly phase: "completion-callback" },
  receivedAt: Date,
  signal: AbortSignal,
): Promise<void> {
  signal.throwIfAborted();
  const event = {
    _time: receivedAt.toISOString(),
    schema_version: 2 as const,
    type: "run_phase_mark" as const,
    source: "callback" as const,
    run_id: identity.runId,
    user_id: identity.userId,
    org_id: identity.orgId,
    phase: mark.phase,
    ...(mark.phase === "generation-start"
      ? { generation_kind: mark.kind, research_skipped: mark.skipResearch }
      : {}),
  };
  const dataset = getDatasetName("web-logs");
  if (currentRequestRuntime()) {
    writeNativeTelemetry(dataset, event);
    return;
  }
  // The completion callback already bounds both its identity lookup and delivery.
  const deliverySignal =
    mark.phase === "completion-callback"
      ? signal
      : AbortSignal.any([signal, AbortSignal.timeout(5000)]);
  await ingestAxiomDirect(dataset, [event], deliverySignal);
}
