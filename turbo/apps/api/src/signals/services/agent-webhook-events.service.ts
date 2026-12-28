import { command } from "ccstate";

import type { AgentEvent, RunEventBatch } from "../../lib/run-events";
import { eventDeliveryUnavailable } from "../../lib/error";
import { logger } from "../../lib/log";
import {
  isForeignKeyViolation,
  isLockNotAvailable,
  safeSqlStateCode,
} from "../../lib/pg-errors";
import { now } from "../../lib/time";
import { materializeRunOutputEvents$ } from "./run-output-materialization.service";
import {
  AgentEventRunNotFoundError,
  RunOutputDiagnostics,
} from "./run-content-ownership.service";
import { settle } from "../utils";

const L = logger("webhook:events");

function eventRange(events: readonly AgentEvent[]): {
  readonly firstSequence: number;
  readonly lastSequence: number;
} {
  return {
    firstSequence: events[0]!.sequenceNumber,
    lastSequence: events[events.length - 1]!.sequenceNumber,
  };
}

export const receiveAgentEvents$ = command(
  async ({ set }, payload: RunEventBatch, signal: AbortSignal) => {
    const range = eventRange(payload.events);
    const receipt = {
      status: 200 as const,
      body: { received: payload.events.length, ...range },
    };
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
        return receipt;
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
          errorCode: safeSqlStateCode(projectionResult.error),
          ...outputFailure,
        });
      }
      return eventDeliveryUnavailable(
        "Agent event delivery is temporarily unavailable",
      );
    }

    if (projectionResult.value === "accepted") {
      L.debug(
        `Events ${range.firstSequence}-${range.lastSequence} accepted for run ${payload.runId} (${now() - startedAt}ms)`,
      );
    }
    return receipt;
  },
);
