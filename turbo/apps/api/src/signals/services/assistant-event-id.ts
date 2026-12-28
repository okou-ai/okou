import { v5 as uuidv5 } from "uuid";

const ASSISTANT_EVENT_ID_NAMESPACE = "bfec4fb6-d5b8-43e4-a72a-9f58f87d7e01";
const INTEGRATION_COMPLETION_FALLBACK_EVENT_ID_NAMESPACE =
  "d1cbb152-c744-432a-8cbe-ff7846ef11b7";
const RUN_TIME_BUDGET_EVENT_ID_NAMESPACE =
  "354e77a2-8a0a-48f3-9414-97a5ea08727f";

export function assistantEventIdForRunEvent(
  runId: string,
  runEventId: string,
): string {
  return uuidv5(`${runId}:${runEventId}`, ASSISTANT_EVENT_ID_NAMESPACE);
}

export function storedAssistantEventIdentity(
  runId: string,
  runEventId: string,
) {
  const hasLoneSurrogate = /\p{Surrogate}/u.test(runEventId);
  // Keep the streaming UUID for every UTF-8 ID, including NUL. A lone
  // surrogate cannot be UTF-8 encoded. A JSON tuple escapes it without
  // colliding with the normal run UUID prefix or a literal escape.
  const id = hasLoneSurrogate
    ? uuidv5(JSON.stringify([runId, runEventId]), ASSISTANT_EVENT_ID_NAMESPACE)
    : assistantEventIdForRunEvent(runId, runEventId);
  return {
    id,
    runEventId:
      hasLoneSurrogate || runEventId.includes("\0")
        ? JSON.stringify(runEventId)
        : runEventId,
  };
}

export function integrationCompletionFallbackEventIdForRun(
  runId: string,
): string {
  return uuidv5(runId, INTEGRATION_COMPLETION_FALLBACK_EVENT_ID_NAMESPACE);
}

export function runTimeBudgetEventIdForRun(runId: string): string {
  return uuidv5(runId, RUN_TIME_BUDGET_EVENT_ID_NAMESPACE);
}
