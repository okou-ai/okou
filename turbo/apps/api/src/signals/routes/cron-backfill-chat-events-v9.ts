import { trace } from "@opentelemetry/api";
import { cronBackfillChatEventsV9Contract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import type { RouteEntry } from "../route-entry";
import {
  backfillChatEventsV9$,
  type ChatEventV9BackfillStats,
} from "../services/cron-backfill-chat-events-v9.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const COMPLETION_DATASET = "web-logs";
const COMPLETION_CONTEXT = "api:cron:backfill-chat-events-v9";

function recordChatEventV9BackfillCompleted(
  result: ChatEventV9BackfillStats,
): void {
  const traceId = trace.getActiveSpan()?.spanContext().traceId;
  ingestToAxiom(getDatasetName(COMPLETION_DATASET), [
    {
      _time: nowDate().toISOString(),
      level: "info",
      message: "Completed chat event V9 backfill",
      source: "api",
      type: "chat_event_v9_backfill_completed",
      context: COMPLETION_CONTEXT,
      deploymentCommitSha: env("GIT_COMMIT_SHA"),
      ...(traceId === undefined ? {} : { trace_id: traceId }),
      ...result,
    },
  ]);
}

const backfillChatEventsV9Route$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }

    const result = await set(backfillChatEventsV9$, signal);
    signal.throwIfAborted();
    recordChatEventV9BackfillCompleted(result);
    return {
      status: 200 as const,
      body: { success: true as const, ...result },
    };
  },
);

export const cronBackfillChatEventsV9Routes: readonly RouteEntry[] = [
  {
    route: cronBackfillChatEventsV9Contract.backfill,
    handler: backfillChatEventsV9Route$,
  },
];
