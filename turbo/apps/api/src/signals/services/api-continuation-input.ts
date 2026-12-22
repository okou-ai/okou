import { randomUUID } from "node:crypto";
import { v5 as uuidv5 } from "uuid";
import { object, literal, string } from "zod";
import {
  continuationSchema,
  type ApiContinuation,
} from "../../lib/api-continuation";
import { nowDateSql } from "../../lib/time";
import { encryptSecretValue } from "./crypto.utils";

// A lost external response is ambiguous. An operator must reconcile it
// before any new attempt can be authorized.
export const singleAttemptKinds: readonly string[] = [
  "terminal-push",
  "launch-observations",
  "terminal-delivery",
  "terminal-settlement",
  "slack-sharing-prompt",
  "agentphone-queue",
  "telegram-queue",
  "teams-queue",
];
const namespace = "fd3370e5-0240-4abb-8d6f-6ee9f087a542";
export const envelope = object({
  version: literal(1),
  key: string(),
  input: continuationSchema,
});
function taskKey(input: ApiContinuation) {
  if (input.kind === "runner-cancel") {
    // A user may escalate a cooperative stop. The second request is distinct.
    return operationKey(input.kind, JSON.stringify([input.runId, input.mode]));
  }
  // Distinct Slack events can refer to the same message and URL.
  const source =
    "ingressId" in input
      ? input.ingressId
      : "runId" in input
        ? input.runId
        : "eventId" in input
          ? input.eventId
          : "jobId" in input
            ? input.jobId
            : "enqueueCommit" in input
              ? input.enqueueCommit?.eventId
              : undefined;
  // A queue can be woken many times. Only a particular committed event
  // (or run) identifies an operation that must not be repeated.
  return source ? operationKey(input.kind, source) : randomUUID();
}

export function operationKey(kind: ApiContinuation["kind"], source: string) {
  return uuidv5(JSON.stringify([kind, source]), namespace);
}
export function sealContinuation(job: ApiContinuation) {
  const input = continuationSchema.parse(job);
  const key = taskKey(input);
  return {
    kind: input.kind,
    taskKey: key,
    availableAt: nowDateSql(),
    encryptedInput: encryptSecretValue(
      JSON.stringify({ version: 1, key, input }),
    ),
  };
}
