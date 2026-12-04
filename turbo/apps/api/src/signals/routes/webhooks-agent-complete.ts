import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import { deliverAtomWorkflowEvents$ } from "../services/atom-workflow-event-delivery.service";
import { workflowRewardSourceEventId } from "../services/workflow-reward-source-publication";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { webhookCompleteContract } from "@okouai/api-contracts/contracts/webhooks";
import { command, computed } from "ccstate";
import { logger } from "../../lib/log";
import { apiStartTime$, authorization$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import { dispatchCompleteSideEffects$ } from "../services/agent-run-lifecycle.service";
import { scheduleReleasedSlotPicks$ } from "../services/pick-chat-run.service";
import {
  createAgentRunCompletion,
  type CompleteSideEffectsInput,
} from "../services/agent-webhook-complete.service";
import { createRunPhaseCallback } from "../services/run-phase-callback.service";
import {
  createRequiredTerminalChatCallback,
  type RequiredTerminalChatCallbackResult,
} from "../services/required-terminal-chat-callback.service";
import { settle, settleIncludingAbort, tapError } from "../utils";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

const scheduleWorkflowProgress$ = command(
  (
    { set },
    completedId: string | null | undefined,
    transition: CompleteSideEffectsInput | undefined,
    signal: AbortSignal,
  ) => {
    if (completedId) {
      waitUntil(
        set(deliverAtomWorkflowEvents$, { sourceEventId: completedId }, signal),
      );
      waitUntil(set(refreshGetStartedTask$, completedId, signal));
    } else if (
      transition?.kind === "terminal" &&
      transition.firstTerminalTransition &&
      transition.status !== "completed"
    ) {
      waitUntil(
        set(
          refreshGetStartedTask$,
          workflowRewardSourceEventId("run", transition.runId),
          signal,
        ),
      );
    }
  },
);

const L = logger("webhook:complete");

function createAuthorizedCompletion(runId: string) {
  return computed((get) => {
    const auth = getSandboxAuthForRun(runId, get(authorization$));
    if (!auth) {
      return null;
    }
    return {
      auth,
      completion: createAgentRunCompletion(runId, auth.userId),
    };
  });
}

const completeBody$ = bodyResultOf(webhookCompleteContract.complete);
const completeRequest$ = computed(async (get) => {
  const bodyResult = await get(completeBody$);
  if (!bodyResult.ok) {
    return bodyResult;
  }
  return {
    ...bodyResult,
    authorizedCompletion$: createAuthorizedCompletion(bodyResult.data.runId),
    requiredChatCallback: createRequiredTerminalChatCallback(
      bodyResult.data.runId,
    ),
  };
});

const completionIdentity$ = computed(async (get) => {
  const request = await get(completeRequest$);
  return request.ok ? (get(request.authorizedCompletion$)?.auth ?? null) : null;
});
const phaseCallback = createRunPhaseCallback(completionIdentity$);

const completeAgentRunRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const receivedAt = new Date(get(apiStartTime$));
    const bodyResult = await get(completeRequest$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const body = bodyResult.data;
    const authorized = get(bodyResult.authorizedCompletion$);
    if (!authorized) {
      return unauthorizedRunMismatch;
    }

    const result = await set(
      authorized.completion.complete$,
      { auth: authorized.auth, body },
      signal,
    );
    if (
      result.status === 200 &&
      result.sideEffects?.kind === "terminal" &&
      result.sideEffects.firstTerminalTransition &&
      result.sideEffects.status === "completed"
    ) {
      const telemetrySignal = AbortSignal.any([
        signal,
        AbortSignal.timeout(5000),
      ]);
      waitUntil(
        settleIncludingAbort(
          set(phaseCallback.record$, receivedAt, telemetrySignal),
        ),
      );
    }
    if (result.status === 200) {
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      set(
        scheduleWorkflowProgress$,
        result.workflowCompletionEventId,
        result.sideEffects,
        signal,
      );
    }
    signal.throwIfAborted();

    if (result.status === 200 && result.sideEffects?.kind === "terminal") {
      const requiredResult = await settle(
        set(bodyResult.requiredChatCallback.dispatch$, signal),
      );
      signal.throwIfAborted();
      const required: RequiredTerminalChatCallbackResult = requiredResult.ok
        ? requiredResult.value
        : {
            success: false,
            error:
              requiredResult.error instanceof Error
                ? requiredResult.error.message
                : "Canonical terminal chat callback failed",
          };
      if (!requiredResult.ok) {
        L.error("Required terminal chat callback dispatch threw", {
          runId: result.sideEffects.runId,
          error: requiredResult.error,
        });
      }

      const backgroundSignal = new AbortController().signal;
      waitUntil(
        tapError(
          set(
            dispatchCompleteSideEffects$,
            { ...result.sideEffects, skipChatCallback: true },
            backgroundSignal,
          ),
          (error) => {
            L.error("dispatchCompleteSideEffects failed", {
              runId: result.sideEffects?.runId,
              error,
            });
          },
        ),
      );

      if (!required.success) {
        return createErrorResponse(
          "INTERNAL_SERVER_ERROR",
          "Failed to finalize terminal chat callback",
        );
      }
    } else if (result.status === 200 && result.sideEffects) {
      waitUntil(
        tapError(
          set(dispatchCompleteSideEffects$, result.sideEffects, signal),
          (error) => {
            L.error("dispatchCompleteSideEffects failed", {
              runId: result.sideEffects?.runId,
              error,
            });
          },
        ),
      );
    }

    return {
      status: result.status,
      body: result.body,
    };
  },
);

export const webhooksAgentCompleteRoutes: readonly RouteEntry[] = [
  {
    route: webhookCompleteContract.complete,
    handler: completeAgentRunRoute$,
  },
];
