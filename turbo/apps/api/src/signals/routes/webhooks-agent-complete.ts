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
import { requestIO } from "../context/request-io";
import type { RouteEntry } from "../route-entry";
import { operationKey } from "../services/api-continuation-input";
import { consumeContinuation } from "../services/api-continuation.service";
import { dispatchCompleteSideEffects$ } from "../services/agent-run-lifecycle.service";
import { scheduleReleasedSlotPicks$ } from "../services/pick-chat-run.service";
import {
  createAgentRunCompletion,
  type CompletionSuccessResponse,
} from "../services/agent-webhook-complete.service";
import { createRunPhaseCallback } from "../services/run-phase-callback.service";
import { warmCommittedMemoryPeers$ } from "../services/runner-memory-warm.service";
import { bestEffort, settleIncludingAbort, tapError } from "../utils";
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
      const phaseMark = firstSuccessfulCompletion
        ? settleIncludingAbort(
            set(
              phaseCallback.record$,
              new Date(get(apiStartTime$)),
              AbortSignal.any([signal, AbortSignal.timeout(5000)]),
            ),
          )
        : undefined;

      // The terminal marker, slot release and both obligations committed
      // together. Start promptly while connected. A disconnected request
      // leaves any unclaimed work for the scheduled Workflow scan.
      const { runId } = result.sideEffects;
      for (const kind of [
        "terminal-delivery",
        "terminal-settlement",
      ] as const) {
        const outcome = await settleIncludingAbort(() => {
          return consumeContinuation(
            AbortSignal.timeout(90_000),
            operationKey(kind, runId),
            requestIO().wake,
          );
        });
        signal.throwIfAborted();
        if (!outcome.ok || outcome.value === "failed") {
          L.error("Terminal task requires reconciliation", { runId, kind });
        }
      }

      // The archive query starts as soon as we call set(). Give the terminal
      // chat callback and released-slot picks first access to the pool.
      if (firstSuccessfulCompletion && result.memoryWarmSource) {
        requestIO().hint(
          set(warmCommittedMemoryPeers$, result.memoryWarmSource, signal),
        );
      }
      await phaseMark;
    } else {
      set(scheduleReleasedSlotPicks$, result.releasedSlots, signal);
      if (result.sideEffects) {
        await bestEffort(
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
