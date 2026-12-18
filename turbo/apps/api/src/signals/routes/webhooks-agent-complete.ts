import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import { workflowTaskSourceEventId } from "../services/workflow-task-events";
import { finalizeActivity$ } from "../services/activity-panel.service";
import {
  runWebhookContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { command, computed } from "ccstate";
import { logger } from "../../lib/log";
import { apiStartTime$, authorization$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import { dispatchRunCallbacks$ } from "../services/agent-run-callback.service";
import { dispatchCompleteSideEffects$ } from "../services/agent-run-lifecycle.service";
import { scheduleReleasedSlotPicks$ } from "../services/pick-chat-run.service";
import {
  createAgentRunCompletion,
  type CompleteSideEffectsInput,
} from "../services/agent-webhook-complete.service";
import { createRunPhaseCallback } from "../services/run-phase-callback.service";
import { warmCommittedMemoryPeers$ } from "../services/runner-memory-warm.service";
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
      waitUntil(set(refreshGetStartedTask$, completedId, signal));
    } else if (
      transition?.kind === "terminal" &&
      transition.firstTerminalTransition &&
      transition.status !== "completed"
    ) {
      waitUntil(
        set(
          refreshGetStartedTask$,
          workflowTaskSourceEventId("run", transition.runId),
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
    if (result.status === 200 && result.sideEffects?.kind === "terminal") {
      const firstSuccessfulCompletion =
        result.sideEffects.firstTerminalTransition &&
        result.sideEffects.status === "completed";
      if (firstSuccessfulCompletion) {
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

      // Delivery failures are logged, never retried: the completion is still
      // acknowledged so the runner does not resend it.
      const chatCallback = await settle(
        set(
          dispatchRunCallbacks$,
          {
            runId: body.runId,
            status: result.sideEffects.status,
            settleWorkflowAutomation: false,
            ...(result.sideEffects.runSnapshot
              ? { runSnapshot: result.sideEffects.runSnapshot }
              : {}),
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (!chatCallback.ok) {
        L.error("Terminal chat callback dispatch threw", {
          runId: result.sideEffects.runId,
          error: chatCallback.error,
        });
      }

      // Schedule released-slot picks after the terminal chat event lands so a
      // queued follow-up in the same thread observes run.completed / run.failed.
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      set(
        scheduleWorkflowProgress$,
        result.workflowCompletionEventId,
        result.sideEffects,
        signal,
      );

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

      // The archive query starts as soon as we call set(). Give the terminal
      // chat callback and released-slot picks first access to the pool.
      if (firstSuccessfulCompletion && result.memoryWarmSource) {
        waitUntil(
          set(warmCommittedMemoryPeers$, result.memoryWarmSource, signal),
        );
      }
    } else if (result.status === 200) {
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      set(
        scheduleWorkflowProgress$,
        result.workflowCompletionEventId,
        result.sideEffects,
        signal,
      );
      if (result.sideEffects) {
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
    }

    return {
      status: result.status,
      body: result.body,
    };
  },
);

const activityBody$ = bodyResultOf(runWebhookContract.finalActivity);
const finalActivityRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const body = await get(activityBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const auth = getSandboxAuthForRun(body.data.runId, get(authorization$));
    if (!auth) {
      return unauthorizedRunMismatch;
    }
    // The Guest can disconnect immediately. This request owns no completion work.
    if (auth.threadId) {
      waitUntil(
        settleIncludingAbort(
          set(
            finalizeActivity$,
            auth,
            body.data.entries,
            body.data.provisionalActivity,
            AbortSignal.timeout(8000),
          ),
        ),
      );
    }
    return { status: 204 as const, body: undefined };
  },
);

export const webhooksAgentCompleteRoutes: readonly RouteEntry[] = [
  {
    route: runWebhookContract.finalActivity,
    handler: finalActivityRoute$,
    requestBodyPolicy: {
      maxBytes: 128 * 1024,
      tooLargeMessage: "Final activity is too large",
    },
  },
  {
    route: webhookCompleteContract.complete,
    handler: completeAgentRunRoute$,
  },
];
