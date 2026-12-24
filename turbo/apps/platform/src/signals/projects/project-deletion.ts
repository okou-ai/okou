import { command, computed, state } from "ccstate";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { now } from "../../lib/time.ts";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import { chatThreadByIdContract } from "@okouai/api-contracts/client/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { pendingChatThreadActions$ } from "../chat-page/chat-thread-submission.ts";
import {
  canonicalProjectChatThreads$,
  eventDrivenChatThreads$,
  registerOptimisticChatThreadEvent$,
  catchUpChatThreadEventSource$,
} from "../chat-page/chat-thread-event-sourcing.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { pathParams$ } from "../route.ts";
import {
  closeProjectDialog$,
  projectDialogSession$,
  type ProjectDialog,
} from "./project-ui.ts";
import {
  deleteProjectWithEventId$,
  markProjectDeletedOptimistically$,
} from "./projects.ts";

const EMPTY_DELETION_THREADS: readonly EventDrivenChatThread[] = Object.freeze(
  [],
);

// Synchronize only on permanent deletion. Pending local moves must never
// authorize deleting a thread that still belongs to a different project.
const syncProjectDeletionThreads$ = command(
  async ({ get, set }, projectId: string, signal: AbortSignal) => {
    await set(catchUpChatThreadEventSource$, signal);
    signal.throwIfAborted();
    return get(canonicalProjectChatThreads$).filter((thread) => {
      return thread.projectId === projectId;
    });
  },
);

const navigateAfterProjectDeletion$ = command(
  async (
    { get, set },
    projectId: string,
    deletedThreadIds: readonly string[],
    attemptedThreadIds: readonly string[],
    signal: AbortSignal,
  ) => {
    const currentThreadId = get(currentChatThreadId$);
    if (
      (currentThreadId && deletedThreadIds.includes(currentThreadId)) ||
      get(pathParams$)?.projectId === projectId
    ) {
      await set(navigateToNewChat$, signal);
    } else if (
      currentThreadId &&
      attemptedThreadIds.includes(currentThreadId)
    ) {
      // A failed response may still have deleted the open chat. Leaving the
      // Project alone is not proof of deletion: it could have moved elsewhere.
      const current = await accept(
        get(apiClient$)(chatThreadByIdContract).get({
          params: { id: currentThreadId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      if (current.status === 404) {
        await set(navigateToNewChat$, signal);
      }
    }
  },
);

type DeleteDialog = Extract<ProjectDialog, { kind: "delete" }>;

function hasPendingThreadAction(
  threads: readonly EventDrivenChatThread[],
  pending: ReadonlySet<string>,
) {
  return threads.some((thread) => {
    return pending.has(thread.id);
  });
}

function createDeletionSession(dialog: DeleteDialog) {
  const { projectId } = dialog;
  const confirmation$ = state<readonly EventDrivenChatThread[] | null>(null);
  const changed$ = state(false);
  const deletedThreadIds$ = state<readonly string[]>([]);
  const attemptedThreadIds$ = state<readonly string[]>([]);
  const projectDeleteEventId$ = state<string | null>(null);

  const review$ = command(
    (
      { set },
      threads: readonly EventDrivenChatThread[] | null,
      changed = false,
    ) => {
      set(confirmation$, threads);
      set(changed$, changed);
    },
  );
  const finish$ = command(
    async ({ get, set }, eventId: string, signal: AbortSignal) => {
      set(markProjectDeletedOptimistically$, projectId, eventId);
      set(closeProjectDialog$, dialog);
      await set(
        navigateAfterProjectDeletion$,
        projectId,
        get(deletedThreadIds$),
        get(attemptedThreadIds$),
        signal,
      );
    },
  );
  const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
    const confirmed = get(confirmation$);
    if (!confirmed) {
      return;
    }
    const existingDeleteEventId = get(projectDeleteEventId$);
    if (existingDeleteEventId) {
      // A lost final response or failed synchronization must not replay the
      // batch. Read the Project before reusing its original operation receipt.
      const project = await accept(
        get(apiClient$)(projectsContract).get({
          params: { id: projectId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      if (project.status === 404) {
        signal.throwIfAborted();
        await set(finish$, existingDeleteEventId, signal);
        return;
      }
    }
    // Reconcile before each attempt. A failed request may already have deleted
    // its thread, and membership may have changed while confirmation was open.
    const current = await set(syncProjectDeletionThreads$, projectId, signal);
    signal.throwIfAborted();
    const confirmedIds = new Set(
      confirmed.map((thread) => {
        return thread.id;
      }),
    );
    if (
      current.length !== confirmed.length ||
      current.some((thread) => {
        return !confirmedIds.has(thread.id);
      })
    ) {
      set(review$, current, true);
      return;
    }
    // Check the whole confirmed batch before deleting even its first member.
    if (hasPendingThreadAction(confirmed, get(pendingChatThreadActions$))) {
      return;
    }
    const client = get(apiClient$)(chatThreadByIdContract);
    for (const thread of current) {
      const eventId = crypto.randomUUID();
      set(attemptedThreadIds$, (ids) => {
        return ids.includes(thread.id) ? ids : [...ids, thread.id];
      });
      await accept(
        client.delete({
          params: { id: thread.id },
          query: { eventId },
          fetchOptions: { signal },
        }),
        [204],
        signal,
      );
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "deleted",
        chatThreadId: thread.id,
      });
      set(deletedThreadIds$, (ids) => {
        return [...ids, thread.id];
      });
      set(confirmation$, (remaining) => {
        return (
          remaining?.filter((item) => {
            return item.id !== thread.id;
          }) ?? null
        );
      });
    }
    const remaining = await set(syncProjectDeletionThreads$, projectId, signal);
    signal.throwIfAborted();
    if (remaining.length > 0) {
      set(review$, remaining, true);
      return;
    }
    const eventId =
      existingDeleteEventId ??
      createProjectOperationId(now(), crypto.randomUUID());
    set(projectDeleteEventId$, eventId);
    await set(deleteProjectWithEventId$, projectId, eventId, signal);
    signal.throwIfAborted();
    await set(finish$, eventId, signal);
  });

  return {
    dialog,
    confirmation$: computed((get) => {
      return get(confirmation$);
    }),
    changed$: computed((get) => {
      return get(changed$);
    }),
    review$,
    remove$,
  };
}

const deletionSession$ = computed((get) => {
  const dialog = get(projectDialogSession$);
  return dialog?.kind === "delete" ? createDeletionSession(dialog) : null;
});

export const projectDeletionThreads$ = computed((get) => {
  const session = get(deletionSession$);
  if (!session) {
    return EMPTY_DELETION_THREADS;
  }
  return get(eventDrivenChatThreads$).filter((thread) => {
    return thread.projectId === session.dialog.projectId;
  });
});

export const projectDeletionConfirmation$ = computed((get) => {
  const session = get(deletionSession$);
  return session ? get(session.confirmation$) : null;
});
export const projectThreadDeletionBlocked$ = computed((get) => {
  const confirmed = get(projectDeletionConfirmation$);
  return (
    confirmed !== null &&
    hasPendingThreadAction(confirmed, get(pendingChatThreadActions$))
  );
});
export const projectDeletionChanged$ = computed((get) => {
  const session = get(deletionSession$);
  return session ? get(session.changed$) : false;
});
export const confirmProjectThreadDeletion$ = command(
  ({ get, set }, dialog: DeleteDialog) => {
    const session = get(deletionSession$);
    if (session?.dialog !== dialog) {
      return;
    }
    const threads = get(projectDeletionThreads$);
    if (threads.length > 0) {
      set(session.review$, threads);
    }
  },
);
export const backFromProjectThreadDeletion$ = command(({ get, set }) => {
  const session = get(deletionSession$);
  if (session) {
    set(session.review$, null);
  }
});
export const deleteProjectAndThreads$ = command(
  async ({ get, set }, dialog: DeleteDialog, signal: AbortSignal) => {
    const session = get(deletionSession$);
    if (session?.dialog === dialog) {
      await set(session.remove$, signal);
    }
  },
);
