import pLimit from "p-limit";
import { syncProjectFolders$ } from "./project-git.ts";
import { sameMetadataEvents } from "../chat-database/same-metadata-events.ts";
import { metadataEventCursor } from "../external/idb-metadata-event-store.ts";
import { rememberProjectHome$ } from "./project-path.ts";
import { createOptimisticEdits } from "../chat-database/optimistic-edits.ts";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import {
  expandProject$,
  forgetProjectExpansion$,
  restoreProjectExpansion$,
} from "./project-expansion.ts";
import {
  closeProjectDialog$,
  projectDialog$,
  type ProjectDialog,
  type ProjectEditorFolder,
} from "./project-ui.ts";
import { now, nowDate } from "../../lib/time.ts";
import { command, computed, state, type Computed } from "ccstate";
import { projectsContract } from "@okouai/api-contracts/client/projects";
import type {
  Project,
  ProjectEvent,
  projectEventQueryResultSchema,
} from "@okouai/api-contracts/validators/projects";
import { replayProjectEvents } from "@okouai/core/project-event-replay";
import {
  compareProjectSortOrder,
  lastProjectSortOrder,
  moveProjectSortOrder,
} from "@okouai/core/project-sort-order";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import type { infer as zInfer } from "zod";
import { queryProjectEventDatabase$ } from "../chat-database/signals.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import { accept } from "../../lib/accept.ts";
import { detachedNavigateTo$, pathParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import {
  eventDrivenChatThreads$,
  registerOptimisticChatThreadEvent$,
} from "../chat-page/chat-thread-event-sourcing.ts";

type OptimisticProjectRename = Pick<
  ProjectEvent,
  "id" | "projectId" | "createdAt"
> & {
  readonly name: string;
};
type OptimisticProjectArchive = Pick<
  ProjectEvent,
  "id" | "projectId" | "createdAt"
> & {
  readonly archived: boolean;
  readonly lastArchivedAt: Project["lastArchivedAt"];
};
interface OptimisticProjectMove {
  readonly id: string;
  readonly updates: readonly { projectId: string; sortOrder: string }[];
}
interface OptimisticProjectDelete {
  readonly id: string;
  readonly projectId: string;
}
const EMPTY_PROJECTS: readonly Project[] = Object.freeze([]);

function sameProjectIds(
  previous: ReadonlySet<string>,
  next: ReadonlySet<string>,
): boolean {
  if (previous.size !== next.size) {
    return false;
  }
  for (const id of next) {
    if (!previous.has(id)) {
      return false;
    }
  }
  return true;
}

function createProjectEdits(persistedIds$: Computed<ReadonlySet<string>>) {
  return {
    creates: createOptimisticEdits<{
      readonly id: string;
      readonly project: Project;
      readonly confirmation: Promise<unknown>;
      readonly confirmed: boolean;
    }>(persistedIds$, () => {
      return null;
    }),
    renames: createOptimisticEdits<OptimisticProjectRename>(
      persistedIds$,
      (edit) => {
        return edit.projectId;
      },
    ),
    archives: createOptimisticEdits<OptimisticProjectArchive>(
      persistedIds$,
      (edit) => {
        return edit.projectId;
      },
    ),
    // Reorders serialize across the entire list, including compacted predecessors.
    moves: createOptimisticEdits<OptimisticProjectMove>(persistedIds$, () => {
      return "order";
    }),
    deletes: createOptimisticEdits<OptimisticProjectDelete>(
      persistedIds$,
      () => {
        return null;
      },
    ),
  };
}

function createProjectState() {
  let deletedIds: ReadonlySet<string> = new Set();
  const events$ = state<zInfer<typeof projectEventQueryResultSchema> | null>(
    null,
  );
  const initialSync$ = state<Promise<void> | null>(null);
  const initialSyncSettled$ = state(false);
  const persistedIds$ = computed((get) => {
    return new Set(
      get(events$)?.events.map((event) => {
        return event.id;
      }),
    );
  });
  const edits = createProjectEdits(persistedIds$);
  const sync$ = command(
    async (
      { get, set },
      frontier: SyncFrontierStream | undefined,
      signal: AbortSignal,
    ) => {
      const result = await set(
        queryProjectEventDatabase$,
        {
          dataKey: { kind: "project-event" },
          afterSeqId: null,
          consistency: "catch-up",
          frontier,
        },
        signal,
      );
      signal.throwIfAborted();
      set(initialSyncSettled$, true);
      const current = get(events$);
      // Startup can return its cached list with no new events after a realtime
      // sync has already confirmed a deletion.
      if (
        current &&
        (metadataEventCursor(result) ?? 0) < (metadataEventCursor(current) ?? 0)
      ) {
        return;
      }
      if (!sameMetadataEvents(current, result)) {
        set(events$, result);
        set(syncProjectFolders$);
      }
      if (result.events.length > 0) {
        set(edits.creates.reconcile$);
        set(edits.renames.reconcile$);
        set(edits.archives.reconcile$);
        set(edits.moves.reconcile$);
        set(edits.deletes.reconcile$);
      }
    },
  );
  const hydrateCache$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<number | undefined> => {
      await set(restoreProjectExpansion$, signal);
      signal.throwIfAborted();
      // Cache hydration belongs to the session, not each route. Keep the current
      // Projects mounted while navigation catches up with the canonical stream.
      const existing = get(events$);
      if (existing !== null) {
        return existing.snapshot === null
          ? undefined
          : (metadataEventCursor(existing) ?? 0);
      }
      const cached = await set(
        queryProjectEventDatabase$,
        {
          dataKey: { kind: "project-event" },
          afterSeqId: null,
          consistency: "cache-only",
        },
        signal,
      );
      signal.throwIfAborted();
      if (get(events$) === null) {
        set(events$, cached);
        set(syncProjectFolders$);
      }
      return cached.snapshot === null
        ? undefined
        : (metadataEventCursor(cached) ?? 0);
    },
  );
  const load$ = command(
    async (
      { set },
      frontier: SyncFrontierStream | undefined,
      signal: AbortSignal,
    ) => {
      await set(hydrateCache$, signal);
      signal.throwIfAborted();
      await set(sync$, frontier, signal);
      signal.throwIfAborted();
    },
  );
  return {
    ...edits,
    // Queue writes for this account independently of optimistic event
    // reconciliation. Each caller receives only its own result.
    orderWrites: pLimit(1),
    events$: computed((get) => {
      return get(events$);
    }),
    reuseDeletedIds(next: ReadonlySet<string>) {
      if (!sameProjectIds(deletedIds, next)) {
        deletedIds = next;
      }
      return deletedIds;
    },
    initialSyncSettled$: computed((get) => {
      return get(initialSyncSettled$);
    }),
    hydrateCache$,
    initialize$: command(
      (
        { get, set },
        frontier: SyncFrontierStream | undefined,
        signal: AbortSignal,
      ) => {
        const existing = get(initialSync$);
        if (existing) {
          return existing;
        }
        const promise = set(load$, frontier, signal);
        set(initialSync$, promise);
        return promise;
      },
    ),
    sync$,
  };
}

const projectState$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return createProjectState();
});

export const projects$ = computed((get) => {
  const owner = get(projectState$);
  const value = get(owner.events$);
  const optimisticCreates = get(owner.creates.pending$);
  if (
    !value?.snapshot?.projects.length &&
    !value?.events.length &&
    optimisticCreates.length === 0
  ) {
    return EMPTY_PROJECTS;
  }
  const creations = optimisticCreates.map((event) => {
    return event.project;
  });
  const pending = new Map(
    get(owner.renames.pending$).map((event) => {
      return [event.projectId, event];
    }),
  );
  const pendingArchives = new Map(
    get(owner.archives.pending$).map((event) => {
      return [event.projectId, event];
    }),
  );
  const pendingOrders = new Map(
    get(owner.moves.pending$).flatMap((move) => {
      return move.updates.map((update) => {
        return [update.projectId, update.sortOrder] as const;
      });
    }),
  );
  const pendingDeletes = new Set(
    get(owner.deletes.pending$).map((event) => {
      return event.projectId;
    }),
  );
  const projects = replayProjectEvents(
    [...creations, ...(value?.snapshot?.projects ?? [])],
    value?.events ?? [],
  )
    .filter((project) => {
      return !pendingDeletes.has(project.id);
    })
    .map((project) => {
      const rename = pending.get(project.id);
      const renamed = rename
        ? { ...project, name: rename.name, updatedAt: rename.createdAt }
        : project;
      const archive = pendingArchives.get(project.id);
      const archived = archive
        ? {
            ...renamed,
            archived: archive.archived,
            lastArchivedAt: archive.lastArchivedAt,
            updatedAt:
              archive.createdAt > renamed.updatedAt
                ? archive.createdAt
                : renamed.updatedAt,
          }
        : renamed;
      const sortOrder = pendingOrders.get(project.id);
      return sortOrder === undefined ? archived : { ...archived, sortOrder };
    });
  // Replay already orders the list. Only local rank changes can reorder it.
  return pendingOrders.size ? projects.sort(compareProjectSortOrder) : projects;
});

export const unarchivedProjects$ = computed((get) => {
  return get(projects$).filter((project) => {
    return !project.archived;
  });
});

/**
 * Projects created on this page that the server has not persisted yet. A chat
 * cannot start inside one until its creation lands.
 */
export const unconfirmedProjectIds$ = computed((get) => {
  const owner = get(projectState$);
  return new Set(
    get(owner.creates.pending$)
      .filter((event) => {
        return !event.confirmed;
      })
      .map((event) => {
        return event.project.id;
      }),
  );
});

/**
 * Projects deleted locally or in the current event stream, so former member
 * chats appear outside Projects immediately while thread events catch up.
 */
export const deletedProjectIds$ = computed((get): ReadonlySet<string> => {
  const owner = get(projectState$);
  const ids = new Set<string>();
  for (const event of get(owner.events$)?.events ?? []) {
    if (event.kind === "deleted") {
      ids.add(event.projectId);
    }
  }
  for (const event of get(owner.deletes.edits$)) {
    ids.add(event.projectId);
  }
  return owner.reuseDeletedIds(ids);
});
export const syncProjects$ = command(({ get, set }, signal: AbortSignal) => {
  return set(get(projectState$).sync$, undefined, signal);
});
export const syncProjectsWithFrontier$ = command(
  ({ get, set }, frontier: SyncFrontierStream, signal: AbortSignal) => {
    return set(get(projectState$).sync$, frontier, signal);
  },
);
export const hydrateProjectEventCache$ = command(
  ({ get, set }, signal: AbortSignal) => {
    return set(get(projectState$).hydrateCache$, signal);
  },
);
export const initializeProjectEventSourceWithFrontier$ = command(
  ({ get, set }, frontier: SyncFrontierStream, signal: AbortSignal) => {
    return set(get(projectState$).initialize$, frontier, signal);
  },
);
export const resolveProject$ = command(
  async ({ get, set }, projectId: string, signal: AbortSignal) => {
    const owner = get(projectState$);
    const alreadySettled = get(owner.initialSyncSettled$);
    const existingBeforeSync = get(projects$).find((item) => {
      return item.id === projectId;
    });
    if (existingBeforeSync && alreadySettled) {
      return existingBeforeSync;
    }
    await set(owner.initialize$, undefined, signal);
    signal.throwIfAborted();
    const existing = get(projects$).find((item) => {
      return item.id === projectId;
    });
    if (existing || !alreadySettled) {
      return existing ?? null;
    }
    await set(syncProjects$, signal);
    signal.throwIfAborted();
    return (
      get(projects$).find((item) => {
        return item.id === projectId;
      }) ?? null
    );
  },
);
export const revealCurrentThreadProject$ = command(({ get, set }) => {
  // An open chat reveals its Project the first time; a Project page leaves
  // the Project folded the way its member left it.
  const threadId = get(pathParams$)?.threadId;
  const projectId =
    typeof threadId === "string"
      ? get(eventDrivenChatThreads$).find((thread) => {
          return thread.id === threadId;
        })?.projectId
      : null;
  if (projectId) {
    set(expandProject$, projectId, { ifUnset: true });
  }
});
function operation() {
  return createProjectOperationId(now(), crypto.randomUUID());
}
const waitForProjectCreation$ = command(
  async ({ get }, id: string, signal: AbortSignal) => {
    const creation = get(get(projectState$).creates.edits$).find((event) => {
      return event.project.id === id;
    });
    if (creation) {
      await creation.confirmation;
    }
    signal.throwIfAborted();
  },
);
export const createProject$ = command(
  async (
    { get, set },
    dialog: Extract<ProjectDialog, { kind: "editor" }>,
    name: string,
    folder: ProjectEditorFolder | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { fromThreadId } = dialog;
    const owner = get(projectState$);
    const eventId = operation();
    const createdAt = nowDate().toISOString();
    const sortOrder = lastProjectSortOrder(get(projects$));
    const confirmation = accept(
      get(apiClient$)(projectsContract).create({
        body: {
          id: eventId,
          eventId,
          name,
          fromThreadId,
          ...(folder ? { deviceId: folder.deviceId, path: folder.path } : {}),
        },
        fetchOptions: { signal },
      }),
      [201],
      signal,
    );
    const creation = {
      id: eventId,
      project: {
        id: eventId,
        name: name.trim(),
        sortOrder,
        deviceId: folder?.deviceId ?? null,
        path: folder?.path ?? null,
        createdAt,
        updatedAt: createdAt,
      },
      confirmation,
      confirmed: false,
    };
    set(owner.creates.append$, creation);
    set(expandProject$, eventId);
    const thread = get(eventDrivenChatThreads$).find((item) => {
      return item.id === fromThreadId;
    });
    if (thread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "project_updated",
        chatThreadId: thread.id,
        projectId: eventId,
        createdAt: thread.sortAt,
      });
    }
    if (get(projectDialog$) === dialog) {
      set(closeProjectDialog$, dialog);
      set(detachedNavigateTo$, ROUTES.project, {
        pathParams: { projectId: eventId },
      });
    }
    await confirmation;
    signal.throwIfAborted();
    set(owner.creates.confirm$, { ...creation, confirmed: true });
    if (folder?.homePath) {
      await set(rememberProjectHome$, folder.deviceId, folder.homePath, signal);
    }
  },
);
export const reorderProject$ = command(
  async (
    { get, set },
    projectId: string,
    targetId: string,
    side: "before" | "after",
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const updates = moveProjectSortOrder(
      get(projects$),
      projectId,
      targetId,
      side,
    );
    if (updates.length === 0) {
      return;
    }
    const owner = get(projectState$);
    const eventId = operation();
    set(owner.moves.append$, { id: eventId, updates });
    set(syncProjectFolders$);
    // Only matching persistent events settle these page-local moves.
    await owner.orderWrites(async () => {
      signal.throwIfAborted();
      await set(waitForProjectCreation$, projectId, signal);
      await set(waitForProjectCreation$, targetId, signal);
      await accept(
        get(apiClient$)(projectsContract).reorder({
          params: { id: projectId },
          body: { targetId, side, eventId },
          fetchOptions: { signal },
        }),
        [204],
        signal,
      );
    });
  },
);

export const renameProject$ = command(
  async (
    { get, set },
    id: string,
    name: string,
    dialog: Extract<ProjectDialog, { kind: "editor" }>,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const owner = get(projectState$);
    const eventId = operation();
    set(owner.renames.append$, {
      id: eventId,
      projectId: id,
      name: name.trim(),
      createdAt: nowDate().toISOString(),
    });
    set(closeProjectDialog$, dialog);
    await set(waitForProjectCreation$, id, signal);
    await accept(
      get(apiClient$)(projectsContract).update({
        params: { id },
        body: { name, eventId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
  },
);
export const setProjectArchived$ = command(
  async ({ get, set }, id: string, archived: boolean, signal: AbortSignal) => {
    signal.throwIfAborted();
    const owner = get(projectState$);
    const eventId = operation();
    const createdAt = nowDate().toISOString();
    const project = get(projects$).find((item) => {
      return item.id === id;
    });
    set(owner.archives.append$, {
      id: eventId,
      projectId: id,
      archived,
      lastArchivedAt: archived ? createdAt : project?.lastArchivedAt,
      createdAt,
    });
    set(syncProjectFolders$);
    await set(waitForProjectCreation$, id, signal);
    await accept(
      get(apiClient$)(projectsContract).update({
        params: { id },
        body: { archived, eventId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
  },
);

export const markProjectDeletedOptimistically$ = command(
  ({ get, set }, projectId: string, eventId: string) => {
    const owner = get(projectState$);
    set(owner.deletes.append$, { id: eventId, projectId });
    set(syncProjectFolders$);
  },
);
export const deleteProjectWithEventId$ = command(
  async ({ get, set }, id: string, eventId: string, signal: AbortSignal) => {
    await set(waitForProjectCreation$, id, signal);
    await accept(
      get(apiClient$)(projectsContract).delete({
        params: { id },
        body: { eventId },
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(forgetProjectExpansion$, id);
  },
);
export const deleteProject$ = command(
  async (
    { get, set },
    dialog: Extract<ProjectDialog, { kind: "delete" }>,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const id = dialog.projectId;
    const eventId = operation();
    set(markProjectDeletedOptimistically$, id, eventId);
    set(closeProjectDialog$, dialog);
    if (get(pathParams$)?.projectId === id) {
      set(detachedNavigateTo$, ROUTES.home);
    }
    await set(deleteProjectWithEventId$, id, eventId, signal);
  },
);
export const moveProjectThread$ = command(
  async (
    { get, set },
    threadId: string,
    projectId: string | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const eventId = operation();
    const thread = get(eventDrivenChatThreads$).find((item) => {
      return item.id === threadId;
    });
    if (thread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "project_updated",
        chatThreadId: threadId,
        projectId,
        createdAt: thread.sortAt,
      });
    }
    if (projectId) {
      set(expandProject$, projectId);
      await set(waitForProjectCreation$, projectId, signal);
    }
    if (thread?.projectId && thread.projectId !== projectId) {
      await set(waitForProjectCreation$, thread.projectId, signal);
    }
    await accept(
      get(apiClient$)(projectsContract).membership({
        params: { id: threadId },
        body: { projectId, eventId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
  },
);

export const moveProjectThreadFromDialog$ = command(
  async (
    { set },
    dialog: Extract<ProjectDialog, { kind: "membership" }>,
    projectId: string | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const completion = set(
      moveProjectThread$,
      dialog.threadId,
      projectId,
      signal,
    );
    set(closeProjectDialog$, dialog);
    await completion;
  },
);
