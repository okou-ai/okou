import { waitUntil } from "../context/wait-until";
import { projectCommittedChatThreadSearch$ } from "./chat-event-publication.service";
import { command } from "ccstate";

import type {
  AgentEvent,
  EventConsumerPayload,
} from "../../lib/event-consumer/verify";
import { eventDeliveryUnavailable } from "../../lib/error";
import { logger } from "../../lib/log";
import { isForeignKeyViolation, isLockNotAvailable } from "../../lib/pg-errors";
import { now } from "../../lib/time";
import type { SandboxAuth } from "../../types/auth";
import { ingestAxiomEvents$ } from "./agent-event-consumer-axiom.service";
import {
  materializeRunOutputEvents$,
  publishMaterializedChatProjection$,
  type MaterializedChatProjection,
} from "./agent-event-consumer-run-output.service";
import {
  AgentEventRunNotFoundError,
  RunOutputDiagnostics,
} from "./run-content-ownership.service";
import { joinAll, settle, tapError } from "../utils";

const L = logger("webhook:events");

interface AgentEventsBody {
  readonly runId: string;
  readonly events: readonly AgentEvent[];
}

interface ReceiveAgentEventsParams {
  readonly auth: SandboxAuth;
  readonly body: AgentEventsBody;
}

interface AcceptedAgentEvents {
  readonly payload: EventConsumerPayload;
  readonly chatProjection: MaterializedChatProjection | null;
  readonly debugRun: boolean | null;
}

function eventRange(events: readonly AgentEvent[]): {
  readonly firstSequence: number;
  readonly lastSequence: number;
} {
  return {
    firstSequence: events[0]!.sequenceNumber,
    lastSequence: events[events.length - 1]!.sequenceNumber,
  };
}

function immutableEventPayload(
  auth: SandboxAuth,
  body: AgentEventsBody,
): EventConsumerPayload {
  return Object.freeze({
    runId: body.runId,
    events: Object.freeze([...body.events]),
    context: Object.freeze({
      userId: auth.userId,
      orgId: auth.orgId,
    }),
  });
}

export const dispatchOptionalAgentEventConsumers$ = command(
  async (
    { set },
    accepted: AcceptedAgentEvents,
    signal: AbortSignal,
  ): Promise<void> => {
    const startedAt = now();
    const { payload } = accepted;
    const axiomTrace = tapError(
      set(ingestAxiomEvents$, payload, signal, {
        debugRun: accepted.debugRun,
      }),
      (error) => {
        L.error("Optional Axiom trace delivery failed", {
          runId: payload.runId,
          ...eventRange(payload.events),
          error,
        });
      },
    );

    const chatPublication = (async () => {
      if (accepted.chatProjection) {
        const projection = accepted.chatProjection;
        if (projection.insertedRowCount > 0 && !projection.eventPublished) {
          waitUntil(
            set(
              projectCommittedChatThreadSearch$,
              {
                userId: projection.thread.userId,
                orgId: projection.thread.orgId,
                threadId: projection.thread.chatThreadId,
              },
              signal,
            ),
          );
        }
        await tapError(
          set(
            publishMaterializedChatProjection$,
            accepted.chatProjection,
            signal,
          ),
          (error) => {
            L.error("Optional materialized chat publication failed", {
              runId: payload.runId,
              ...eventRange(payload.events),
              error,
            });
          },
        );
        signal.throwIfAborted();
      }
    })();

    const range = eventRange(payload.events);
    await joinAll([axiomTrace, chatPublication]);
    signal.throwIfAborted();
    L.debug(
      `Optional events ${range.firstSequence}-${range.lastSequence} dispatched for run ${payload.runId} (${now() - startedAt}ms)`,
    );
  },
);

export const receiveAgentEvents$ = command(
  async ({ set }, params: ReceiveAgentEventsParams, signal: AbortSignal) => {
    const payload = immutableEventPayload(params.auth, params.body);
    const range = eventRange(payload.events);
    const startedAt = now();

    L.debug(
      `Delivering events ${range.firstSequence}-${range.lastSequence} for run ${payload.runId}`,
    );
    const diagnostics = new RunOutputDiagnostics();
    const projectionResult = await settle(
      set(
        materializeRunOutputEvents$,
        {
          payload,
          diagnostics,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    const outputFailure = projectionResult.ok
      ? undefined
      : diagnostics.takeFailure(projectionResult.error);
    if (!projectionResult.ok) {
      if (
        projectionResult.error instanceof AgentEventRunNotFoundError ||
        isForeignKeyViolation(projectionResult.error)
      ) {
        L.debug("Ignored events for deleted run", {
          runId: payload.runId,
          ...range,
        });
        return {
          response: {
            status: 200 as const,
            body: {
              received: payload.events.length,
              ...range,
            },
          },
        };
      }
      if (isLockNotAvailable(projectionResult.error)) {
        L.info("Required database run output projection backpressured", {
          runId: payload.runId,
          ...range,
          errorCode: "55P03",
          retryable: true,
          ...outputFailure,
        });
      } else {
        L.error("Required database run output projection failed", {
          runId: payload.runId,
          ...range,
          error: projectionResult.error,
        });
      }
      return {
        response: eventDeliveryUnavailable(
          "Agent event delivery is temporarily unavailable",
        ),
      };
    }

    if (projectionResult.value.outcome !== "accepted") {
      return {
        response: {
          status: 200 as const,
          body: {
            received: payload.events.length,
            ...range,
          },
        },
      };
    }

    L.debug(
      `Events ${range.firstSequence}-${range.lastSequence} accepted for run ${payload.runId} (${now() - startedAt}ms)`,
    );
    return {
      response: {
        status: 200 as const,
        body: {
          received: payload.events.length,
          ...range,
        },
      },
      acceptedEvents: {
        payload: projectionResult.value.payload,
        chatProjection: projectionResult.value.chatProjection,
        debugRun: projectionResult.value.debugRun,
      },
    };
  },
);
