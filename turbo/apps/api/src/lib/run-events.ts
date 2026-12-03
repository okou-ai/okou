import type { webhookEventsContract } from "@okouai/api-contracts/contracts/webhooks";
import type { infer as zInfer } from "zod";

type RunEventsBody = zInfer<(typeof webhookEventsContract.send)["body"]>;

export type AgentEvent = Readonly<RunEventsBody["events"][number]>;

export interface RunEventBatch {
  readonly runId: string;
  readonly events: readonly AgentEvent[];
  readonly owner: {
    readonly userId: string;
    readonly orgId: string;
  };
}
