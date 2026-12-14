import { command } from "ccstate";
import { logger } from "../../lib/log";
import {
  publishCancelToRunnerGroup,
  publishChatThreadUsageChangedSafely,
  publishDesktopShellAuthorizationChangedSafely,
  publishRunQueueChangedForOrgSafely,
} from "../external/realtime";
import { tapError } from "../utils";
import { dispatchRunCallbacks$ } from "./agent-run-callback.service";
import type { CancelRunResult } from "./agent-run-terminal-transition.service";
import { processOrgUsageEvents$ } from "./credit-usage.service";
import { settleDataRouterRun$ } from "./data-router-billing.service";

import { notifyPhoneUseOwner$ } from "./phone-use-notifications.service";

const L = logger("RunCancel");

export function shouldDispatchCancelSideEffects(
  result: CancelRunResult,
): boolean {
  return (
    !result.alreadyCancelled ||
    result.cancellationRecoveryCompleted !== null ||
    result.runnerCancellationChanged
  );
}

async function publishRunnerCancellation(
  result: CancelRunResult,
  signal: AbortSignal,
): Promise<void> {
  if (
    !result.runnerCancellationChanged ||
    (!result.alreadyCancelled && result.previousStatus !== "running") ||
    !result.runnerGroup ||
    result.runnerCancellationMode === null
  ) {
    return;
  }
  await tapError(
    publishCancelToRunnerGroup(
      result.runnerGroup,
      result.runId,
      result.runnerCancellationMode,
    ),
    (error) => {
      L.error("Failed to publish cancel to runner group", {
        runId: result.runId,
        runnerGroup: result.runnerGroup,
        error,
      });
    },
  );
  signal.throwIfAborted();
}

/**
 * Post-cancel side effects:
 *  - Notify the runner group to halt the cancelled run (if it was
 *    running on a runner).
 *  - Reconcile credits via `processOrgUsageEvents$`. The transactional
 *    invariant (events marked processed iff credit deduction succeeds) is
 *    preserved by `processOrgUsageEvents$`.
 *
 * Deferrals (tracked under #12290):
 *  - `triggerAutoRecharge` (Stripe top-up) — sibling follow-up.
 *
 * Fire-and-forget caller: invoke from the route handler via `waitUntil(...)`
 * with a detached background signal after `cancelRun$` commits.
 */
export const dispatchCancelSideEffects$ = command(
  async (
    { set },
    result: CancelRunResult,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!shouldDispatchCancelSideEffects(result)) {
      return;
    }
    // Independent realtime/phone-use notifications run concurrently.
    await Promise.all([
      set(notifyPhoneUseOwner$, result, signal),
      result.chatThreadId !== null
        ? publishDesktopShellAuthorizationChangedSafely(result.userId)
        : Promise.resolve(),
      publishRunnerCancellation(result, signal),
      publishRunQueueChangedForOrgSafely(result.orgId),
    ]);
    signal.throwIfAborted();

    // Terminal callbacks are dispatched once by the first cancellation. A
    // repeated cancellation never redrives an undelivered callback.
    if (result.alreadyCancelled) {
      return;
    }

    const dispatchCallbacksTask = tapError(
      set(
        dispatchRunCallbacks$,
        {
          runId: result.runId,
          status: "failed",
          settleWorkflowAutomation: true,
          runSnapshot: result.runSnapshot,
        },
        signal,
      ),
      (error) => {
        L.error("Failed to dispatch cancel callbacks", {
          runId: result.runId,
          error,
        });
      },
    );

    // A fresh cancellation always came from pending or running, so the
    // cancelled run may have accumulated usage events. Billing reconciliation
    // is independent of terminal callback dispatch, so run both concurrently.
    const billingTask = (async () => {
      await tapError(
        set(
          settleDataRouterRun$,
          {
            runId: result.runId,
            orgId: result.orgId,
            userId: result.userId,
            threadId: result.chatThreadId,
          },
          signal,
        ),
        (error) => {
          L.error(
            "Data Router cancellation billing failed; no retry scheduled",
            {
              runId: result.runId,
              error,
            },
          );
        },
      );
      signal.throwIfAborted();
      await set(processOrgUsageEvents$, result.orgId, signal);
      signal.throwIfAborted();
      if (result.chatThreadId !== null) {
        await publishChatThreadUsageChangedSafely({
          userId: result.userId,
          orgId: result.orgId,
          threadId: result.chatThreadId,
        });
      }
    })();

    await Promise.all([dispatchCallbacksTask, billingTask]);
    signal.throwIfAborted();
  },
);
