import { authRoute } from "../auth/auth-route";
import { organizationAuthContext$ } from "../auth/auth-context";
import { updateActivity$ } from "../services/activity-panel.service";
import {
  runWebhookContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { command, computed } from "ccstate";
import { logger } from "../../lib/log";
import { apiStartTime$, authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import { dispatchRunCallbacks$ } from "../services/agent-run-callback.service";
import { dispatchCompleteSideEffects$ } from "../services/agent-run-lifecycle.service";
import { scheduleReleasedSlotPicks$ } from "../services/pick-chat-run.service";
import {
  createAgentRunCompletion,
  type CompletionSuccessResponse,
} from "../services/agent-webhook-complete.service";
import { createRunPhaseCallback } from "../services/run-phase-callback.service";
import { warmCommittedMemoryPeers$ } from "../services/runner-memory-warm.service";
import { settle, settleIncludingAbort, tapError } from "../utils";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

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
    const bodyResult = await get(completeRequest$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const authorized = get(bodyResult.authorizedCompletion$);
    if (!authorized) {
      return unauthorizedRunMismatch;
    }

    // The marker and slot release now commit together. Keep the request
    // alive for post-commit delivery until those effects have durable owners.
    const work = (async () => {
      const result = await set(
        authorized.completion.complete$,
        { auth: authorized.auth, body: bodyResult.data },
        signal,
      );
      if (result.status === 200) {
        await set(dispatchCompletion$, result, signal);
      }
      return { status: result.status, body: result.body };
    })();
    waitUntil("complete_run", settleIncludingAbort(work));
    return work;
  },
);

const dispatchCompletion$ = command(
  async (
    { get, set },
    result: CompletionSuccessResponse,
    signal: AbortSignal,
  ) => {
    if (result.sideEffects?.kind === "terminal") {
      const firstSuccessfulCompletion =
        result.sideEffects.firstTerminalTransition &&
        result.sideEffects.status === "completed";
      // Resolve the timing switch alongside delivery. A failed mark cannot
      // prevent the terminal event or hold up the released slots.
      const phaseMark = firstSuccessfulCompletion
        ? settleIncludingAbort(
            set(
              phaseCallback.record$,
              new Date(get(apiStartTime$)),
              AbortSignal.any([signal, AbortSignal.timeout(5000)]),
            ),
          )
        : undefined;

      // Delivery failures are logged, never retried: the completion is still
      // acknowledged so the runner does not resend it.
      const chatCallback = await settle(
        set(
          dispatchRunCallbacks$,
          {
            runId: result.sideEffects.runId,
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

      // Keep delivery ahead of the next queued turn in this thread.
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);

      const backgroundSignal = new AbortController().signal;
      waitUntil(
        "dispatch_complete_side_effects",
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
          "warm_memory_peers",
          set(warmCommittedMemoryPeers$, result.memoryWarmSource, signal),
        );
      }
      await phaseMark;
    } else {
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      if (result.sideEffects) {
        waitUntil(
          "dispatch_complete_side_effects",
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
  },
);

const activityBody$ = bodyResultOf(runWebhookContract.activity);
const activityRoute$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(activityBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const auth = get(organizationAuthContext$);
  if (
    (auth.tokenType !== "agent" && auth.tokenType !== "sandbox") ||
    (auth.tokenType === "agent" &&
      !auth.capabilities.includes("sandbox-node:publish")) ||
    auth.runId !== body.data.runId ||
    !auth.chatThreadId
  ) {
    return unauthorizedRunMismatch;
  }
  const terminal = auth.tokenType === "sandbox";
  const timeout = AbortSignal.timeout(8000);
  const work = settleIncludingAbort(
    set(
      updateActivity$,
      {
        runId: auth.runId,
        orgId: auth.orgId,
        userId: auth.userId,
        threadId: auth.chatThreadId,
        terminal,
      },
      body.data.entries,
      body.data.provisionalActivity,
      terminal ? timeout : AbortSignal.any([signal, timeout]),
    ),
  );
  // Keep the terminal submission alive even if the Guest disconnects.
  if (terminal) {
    waitUntil("update_run_activity", work);
  }
  const result = await work;
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { activity: result.ok ? result.value : null },
  };
});

export const webhooksAgentCompleteRoutes: readonly RouteEntry[] = [
  {
    route: runWebhookContract.activity,
    handler: authRoute(
      {
        accept: ["agent", "sandbox"],
        requireOrganization: true,
        acceptAnySandboxCapability: true,
      },
      activityRoute$,
    ),
    requestBodyPolicy: {
      maxBytes: 128 * 1024,
      tooLargeMessage: "Run activity is too large",
    },
  },
  {
    route: webhookCompleteContract.complete,
    handler: completeAgentRunRoute$,
  },
];
