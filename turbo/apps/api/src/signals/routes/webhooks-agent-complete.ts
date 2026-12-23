import { authRoute } from "../auth/auth-route";
import { organizationAuthContext$ } from "../auth/auth-context";
import { updateActivity$ } from "../services/activity-panel.service";
import {
  runWebhookContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { command, computed } from "ccstate";
import { apiStartTime$, authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { requestIO } from "../context/request-io";
import type { RouteEntry } from "../route-entry";
import { handleChatTerminalRun$ } from "../services/internal-chat-run-callback.service";
import { dispatchCompleteSideEffects$ } from "../services/agent-run-lifecycle.service";
import { scheduleReleasedSlotPicks$ } from "../services/pick-chat-run.service";
import {
  createAgentRunCompletion,
  type CompletionSuccessResponse,
} from "../services/agent-webhook-complete.service";
import { createRunPhaseCallback } from "../services/run-phase-callback.service";
import { warmCommittedMemoryPeers$ } from "../services/runner-memory-warm.service";
import { settleIncludingAbort } from "../utils";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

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

    const result = await set(
      authorized.completion.complete$,
      { auth: authorized.auth, body: bodyResult.data },
      signal,
    );
    if (result.status === 200) {
      await set(dispatchCompletion$, result, signal);
    }
    return { status: result.status, body: result.body };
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
      if (firstSuccessfulCompletion) {
        requestIO().telemetry(
          set(
            phaseCallback.record$,
            new Date(get(apiStartTime$)),
            AbortSignal.any([signal, AbortSignal.timeout(5000)]),
          ),
        );
      }

      const { runId, status, runSnapshot } = result.sideEffects;
      // Publish the terminal event before starting the next queued turn.
      // Even a failed delivery must allow the independent settlement to run.
      const delivery = await settleIncludingAbort(
        set(
          handleChatTerminalRun$,
          {
            runId,
            status,
            runSnapshot,
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      await set(
        dispatchCompleteSideEffects$,
        {
          ...result.sideEffects,
          skipChatCallback: true,
        },
        signal,
      );
      if (firstSuccessfulCompletion && result.memoryWarmSource) {
        // An interrupted peer warm must not cancel an unfinished delivery.
        await requestIO().finishRequired();
        signal.throwIfAborted();
        requestIO().hint(
          set(warmCommittedMemoryPeers$, result.memoryWarmSource, signal),
        );
      }
      if (!delivery.ok) {
        throw delivery.error;
      }
      return;
    }
    set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
    if (result.sideEffects) {
      await set(dispatchCompleteSideEffects$, result.sideEffects, signal);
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
  const result = await settleIncludingAbort(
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
