import { command } from "ccstate";
import { sessionOutputDeltaSchema } from "@okouai/api-contracts/validators/realtime";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { logger } from "../log.ts";
import { detach, Reason, throttleCommand } from "../utils.ts";
import { createActiveRunSubscription } from "./active-run-subscription.ts";
import { appendOptimisticSessionOutput$ } from "./optimistic-chat-events.ts";
import { notifyChatEventsChanged$ } from "./chat-event-change-registry.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

const L = logger("SessionOutputStream");
const STREAM_RENDER_INTERVAL_MS = 80;

export function createSessionOutputStreamSignals(
  threadId: string,
  {
    chatEvents$,
    activeRunId$,
    persistedIds$,
  }: Pick<ChatEventSignals, "chatEvents$" | "activeRunId$" | "persistedIds$">,
) {
  const publish$ = command(
    async (
      { get, set },
      runId: string,
      eventId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      // A durable event may have replaced the preview during the interval.
      if (get(activeRunId$) !== runId || get(persistedIds$).has(eventId)) {
        return;
      }
      await set(notifyChatEventsChanged$, chatEvents$, signal);
    },
  );
  // Each new block shows its first fragment immediately. Later notifications
  // read the accumulated text, including the last fragment after a pause.
  const schedulePublish$ = throttleCommand(
    publish$,
    STREAM_RENDER_INTERVAL_MS,
    (runId, eventId) => {
      return `${runId}:${eventId}`;
    },
  );
  const receive$ = command(
    ({ get, set }, payload: unknown, signal: AbortSignal): boolean => {
      signal.throwIfAborted();
      const result = sessionOutputDeltaSchema.safeParse(payload);
      if (
        !result.success ||
        result.data.threadId !== threadId ||
        result.data.runId !== get(activeRunId$)
      ) {
        return false;
      }
      if (
        set(appendOptimisticSessionOutput$, result.data, get(persistedIds$))
      ) {
        // The payload loop awaits this callback before consuming the next
        // fragment. Let the run signal own the pending presentation instead.
        detach(
          set(schedulePublish$, result.data.runId, result.data.eventId, signal),
          Reason.Deferred,
          "publish streaming chat output",
        );
      }
      return false;
    },
  );
  const streamRunOutput$ = command(
    ({ set }, runId: string, signal: AbortSignal): void => {
      set(
        setAblyPayloadLoop$,
        {
          scope: "run-output",
          topic: runId,
          loopCommand$: receive$,
          options: {
            onError: (error) => {
              L.warn("Session output subscription failed", error);
            },
          },
        },
        signal,
      );
    },
  );
  const stream = createActiveRunSubscription(
    chatEvents$,
    activeRunId$,
    streamRunOutput$,
  );
  const subscribe$ = command(({ set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    set(stream.subscribe$, signal);
  });
  return { subscribe$ };
}
