import { synchronizeUserPushBadge$ } from "../services/push-notifications.service";
import { isPlatformTaskThread$ } from "../services/platform-task-thread.service";
import { command } from "ccstate";
import { chatThreadByIdContract } from "@okouai/api-contracts/contracts/chat-threads";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import {
  publishChatIndicatorsChangedSafely,
  publishThreadListChanged,
} from "../external/realtime";
import { notFound, badRequestMessage } from "../../lib/error";
import { logger } from "../../lib/log";
import { cancelRun$ } from "../services/agent-run-cancellation.service";
import type { CancelRunResult } from "../services/agent-run-terminal-transition.service";
import { reconcileAutomationEventWatches$ } from "../services/automation-event-watch-lifecycle.service";
import { deleteChatThreadDraft$ } from "../services/chat-thread-draft-write.service";
import { deleteChatThread$ } from "../services/chat-thread.service";
import { reconcileBrowsers$ } from "../services/browser-reconcile.service";
import { cleanupBrowserScreenshots$ } from "../services/browser-screenshot-cleanup.service";
import { deleteThreadHomeBackup$ } from "../services/home-backup.service";
import { dispatchCancelSideEffects$ } from "../services/run-cancel.service";
import { publishBrowserInvalidationsForRuns } from "../services/remote-runtime-wakeup.service";
import { settle, settleIncludingAbort, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";

const L = logger("ChatThreadDelete");

function chatThreadNotFound() {
  return notFound("Chat thread not found");
}

interface DeleteThreadArgs {
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly eventId?: string;
}

/** Once admitted, deletion owns its finite post-commit cleanup. */
const deleteAndCleanUp$ = command(
  async ({ set }, args: DeleteThreadArgs, signal: AbortSignal) => {
    const result = await set(deleteChatThread$, args, signal);
    signal.throwIfAborted();

    if (result === "conflict") {
      return badRequestMessage("Thread event ID is already in use");
    }
    if (!result.deleted) {
      return chatThreadNotFound();
    }

    // Once deletion commits, a retry will see 404. Register the purge before
    // any independent cleanup can fail or block on a provider.
    waitUntil(
      (async () => {
        const purged = await settleIncludingAbort(
          set(deleteThreadHomeBackup$, args, AbortSignal.timeout(30_000)),
        );
        if (!purged.ok) {
          L.error("Home backup purge failed", {
            threadId: args.threadId,
            error: purged.error,
          });
        }
      })(),
    );

    // Drafts have no foreign key. Surface a draft failure only after the
    // detached Runs have received their cancellation requests.
    const draft = await settle(
      set(deleteChatThreadDraft$, args.threadId, signal),
      signal,
    );
    const cancelledRuns: CancelRunResult[] = [];
    for (const run of result.activeRuns) {
      const cancelled = await set(
        cancelRun$,
        {
          runId: run.runId,
          userId: args.userId,
          orgId: run.orgId,
          runnerCancellationMode: "hard",
        },
        signal,
      );
      signal.throwIfAborted();
      // A Run can finish between the deletion and cancellation statements.
      if (!("alreadyCancelled" in cancelled)) {
        continue;
      }
      cancelledRuns.push(cancelled);
      const backgroundSignal = new AbortController().signal;
      waitUntil(
        tapError(
          set(dispatchCancelSideEffects$, cancelled, backgroundSignal),
          (error) => {
            L.error("dispatchCancelSideEffects failed", {
              runId: cancelled.runId,
              error,
            });
          },
        ),
      );
    }

    if (!draft.ok) {
      throw draft.error;
    }
    await set(
      reconcileAutomationEventWatches$,
      { automations: result.disabledAutomations },
      signal,
    );
    signal.throwIfAborted();
    waitUntil(
      set(synchronizeUserPushBadge$, args.userId, new AbortController().signal),
    );

    // The deleted thread no longer identifies the cancelled Runs in live discovery.
    await publishBrowserInvalidationsForRuns(
      cancelledRuns.filter((run) => {
        return (
          run.runnerCancellationChanged &&
          (run.alreadyCancelled || run.previousStatus === "running")
        );
      }),
      null,
      signal,
    );
    await set(reconcileBrowsers$, args, signal);
    signal.throwIfAborted();
    await set(cleanupBrowserScreenshots$, args.threadId, signal);

    await publishThreadListChanged({ userId: args.userId, orgId: args.orgId });
    signal.throwIfAborted();
    await publishChatIndicatorsChangedSafely({
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();

    return { status: 204 as const, body: undefined };
  },
);

const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadByIdContract.delete));
  const query = get(queryOf(chatThreadByIdContract.delete));
  const args = {
    threadId: params.id,
    userId: auth.userId,
    orgId: auth.orgId,
    eventId: query?.eventId,
  };
  if (await set(isPlatformTaskThread$, args, signal)) {
    return chatThreadNotFound();
  }
  signal.throwIfAborted();

  // A submitted statement may commit before instance cancellation is observed.
  // Register its entire deletion/cleanup owner before awaiting that statement,
  // so committed Run cancellation receipts retain a finite completion owner.
  const completion = set(deleteAndCleanUp$, args, new AbortController().signal);
  waitUntil(completion);
  const result = await completion;
  signal.throwIfAborted();
  return result;
});

export const chatThreadDeleteRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadByIdContract.delete,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      deleteInner$,
    ),
  },
];
