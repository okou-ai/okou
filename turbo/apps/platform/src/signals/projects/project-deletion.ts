import { command, computed, state } from "ccstate";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { now } from "../../lib/time.ts";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import { chatThreadByIdContract } from "@okouai/api-contracts/client/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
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

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.confirmation$
const deletionSession$ = computed((get) => {
  const dialog = get(projectDialogSession$);
  return {
    projectId: dialog?.kind === "delete" ? dialog.projectId : null,
    confirmation$: state<readonly EventDrivenChatThread[] | null>(null),
    changed$: state(false),
    deletedThreadIds$: state<readonly string[]>([]),
    attemptedThreadIds$: state<readonly string[]>([]),
    projectDeleteEventId$: state<string | null>(null),
  };
});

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

export const projectDeletionThreads$ = computed((get) => {
  const projectId = get(deletionSession$).projectId;
  if (!projectId) {
    return EMPTY_DELETION_THREADS;
  }
  return get(eventDrivenChatThreads$).filter((thread) => {
    return thread.projectId === projectId;
  });
});

export const projectDeletionConfirmation$ = computed((get) => {
  return get(get(deletionSession$).confirmation$);
});
export const projectDeletionChanged$ = computed((get) => {
  return get(get(deletionSession$).changed$);
});
export const confirmProjectThreadDeletion$ = command(
  ({ get, set }, dialog: Extract<ProjectDialog, { kind: "delete" }>) => {
    if (get(projectDialogSession$) !== dialog) {
      return;
    }
    const threads = get(projectDeletionThreads$);
    if (threads.length === 0) {
      return;
    }
    const session = get(deletionSession$);
    set(session.confirmation$, threads);
    set(session.changed$, false);
  },
);
export const backFromProjectThreadDeletion$ = command(({ get, set }) => {
  const session = get(deletionSession$);
  set(session.confirmation$, null);
  set(session.changed$, false);
});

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

export const deleteProjectAndThreads$ = command(
  async (
    { get, set },
    dialog: Extract<ProjectDialog, { kind: "delete" }>,
    signal: AbortSignal,
  ) => {
    if (get(projectDialogSession$) !== dialog) {
      return;
    }
    const session = get(deletionSession$);
    const confirmed = get(session.confirmation$);
    if (!session.projectId || !confirmed) {
      return;
    }
    const existingDeleteEventId = get(session.projectDeleteEventId$);
    if (existingDeleteEventId) {
      // A lost final response or failed synchronization must not replay the
      // batch. Read the Project before reusing its original operation receipt.
      const project = await accept(
        get(apiClient$)(projectsContract).get({
          params: { id: session.projectId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      if (project.status === 404) {
        signal.throwIfAborted();
        set(
          markProjectDeletedOptimistically$,
          session.projectId,
          existingDeleteEventId,
        );
        set(closeProjectDialog$, dialog);
        await set(
          navigateAfterProjectDeletion$,
          session.projectId,
          get(session.deletedThreadIds$),
          get(session.attemptedThreadIds$),
          signal,
        );
        return;
      }
    }
    // Reconcile before each attempt. A failed request may already have deleted
    // its thread, and membership may have changed while confirmation was open.
    const current = await set(
      syncProjectDeletionThreads$,
      session.projectId,
      signal,
    );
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
      set(session.confirmation$, current);
      set(session.changed$, true);
      return;
    }
    const client = get(apiClient$)(chatThreadByIdContract);
    for (const thread of current) {
      const eventId = crypto.randomUUID();
      set(session.attemptedThreadIds$, (ids) => {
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
      set(session.deletedThreadIds$, (ids) => {
        return [...ids, thread.id];
      });
      set(session.confirmation$, (remaining) => {
        return (
          remaining?.filter((item) => {
            return item.id !== thread.id;
          }) ?? null
        );
      });
    }
    const remaining = await set(
      syncProjectDeletionThreads$,
      session.projectId,
      signal,
    );
    signal.throwIfAborted();
    if (remaining.length > 0) {
      set(session.confirmation$, remaining);
      set(session.changed$, true);
      return;
    }
    const eventId =
      existingDeleteEventId ??
      createProjectOperationId(now(), crypto.randomUUID());
    set(session.projectDeleteEventId$, eventId);
    await set(deleteProjectWithEventId$, session.projectId, eventId, signal);
    signal.throwIfAborted();
    set(markProjectDeletedOptimistically$, session.projectId, eventId);
    set(closeProjectDialog$, dialog);
    await set(
      navigateAfterProjectDeletion$,
      session.projectId,
      get(session.deletedThreadIds$),
      get(session.attemptedThreadIds$),
      signal,
    );
  },
);
