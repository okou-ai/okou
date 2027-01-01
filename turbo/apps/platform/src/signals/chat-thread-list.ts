import { pathParams$ } from "./route.ts";
import { activeRoute$ } from "./active-route.ts";
import { chatThreadIndicators$ } from "./chat-page/chat-thread-indicators.ts";
import {
  chatThreadFilter$,
  type ChatThreadFilter,
} from "./okou-page/chat-thread-filter.ts";
import {
  threadListStructure$,
  type ChatThreadListStructureEntry,
} from "./chat-page/chat-thread-event-sourcing.ts";
import {
  deletedProjectIds$,
  projects$,
  unarchivedProjects$,
} from "./projects/projects.ts";
import { expandedProjectIds$ } from "./projects/project-expansion.ts";
import { computed, type Computed } from "ccstate";
import { comparePinnedThreads } from "@okouai/core/chat-thread-pin-order";

import {
  buildChatThreadListRows,
  buildChatThreadNavigationList,
  threadRowKey,
  type ChatThreadListRow,
  type ChatThreadNavigationList,
} from "./chat-page/chat-thread-list-rows.ts";

export type MaybeAsync<T> = T | Promise<T>;

export const currentChatThreadId$ = computed((get): string | null => {
  const params = get(pathParams$);
  const threadId = params?.threadId;
  const route = get(activeRoute$);
  if (route !== "chat") {
    return null;
  }
  return typeof threadId === "string" ? threadId : null;
});

export interface ChatThreadListSignals {
  /** Listed chats outside Projects, which own number shortcuts. */
  readonly threads$: Computed<
    MaybeAsync<readonly ChatThreadListStructureEntry[]>
  >;
  /** Listed chats inside Projects, including the ones a fold hides. */
  readonly projectThreads$: Computed<
    MaybeAsync<readonly ChatThreadListStructureEntry[]>
  >;
  readonly rows$: Computed<MaybeAsync<readonly ChatThreadListRow[]>>;
  readonly navigation$: Computed<MaybeAsync<ChatThreadNavigationList>>;
  readonly count$: Computed<MaybeAsync<number>>;
  readonly currentThreadListed$: Computed<MaybeAsync<boolean>>;
  readonly hasHiddenArchivedThreads$: Computed<MaybeAsync<boolean>>;
}

function sortChatThreads(threads: ChatThreadListStructureEntry[]) {
  return threads.sort((left, right) => {
    if (left.pinnedAt === null) {
      return right.pinnedAt === null ? 0 : 1;
    }
    if (right.pinnedAt === null) {
      return -1;
    }
    return comparePinnedThreads(left, right);
  });
}

function threadIdsOf(threads: readonly ChatThreadListStructureEntry[]) {
  return threads.map((thread) => {
    return thread.id;
  });
}

function effectiveProjectId(
  thread: ChatThreadListStructureEntry,
  deletedProjectIds: ReadonlySet<string>,
): string | null {
  return thread.projectId !== null && !deletedProjectIds.has(thread.projectId)
    ? thread.projectId
    : null;
}

const allOutsideProjectThreads$ = computed(
  (get): readonly ChatThreadListStructureEntry[] => {
    const deletedProjectIds = get(deletedProjectIds$);
    return sortChatThreads(
      get(threadListStructure$).filter((thread) => {
        return effectiveProjectId(thread, deletedProjectIds) === null;
      }),
    );
  },
);

const allOutsideProjectThreadIds$ = computed((get): readonly string[] => {
  return threadIdsOf(get(allOutsideProjectThreads$));
});

const allProjectThreads$ = computed(
  (get): readonly ChatThreadListStructureEntry[] => {
    const deletedProjectIds = get(deletedProjectIds$);
    return sortChatThreads(
      get(threadListStructure$).filter((thread) => {
        return effectiveProjectId(thread, deletedProjectIds) !== null;
      }),
    );
  },
);

function createSyncChatThreadListSignals(
  filter: "unarchived" | "all" | "muted",
): ChatThreadListSignals {
  const unarchived = filter === "unarchived";
  const listed = (thread: ChatThreadListStructureEntry) => {
    if (filter === "muted") {
      return thread.muted;
    }
    return !thread.archived;
  };
  const threads$ = computed((get): readonly ChatThreadListStructureEntry[] => {
    const threads = get(allOutsideProjectThreads$);
    return filter === "all" ? threads : threads.filter(listed);
  });
  const threadIds$ = computed((get): readonly string[] => {
    return filter === "all"
      ? get(allOutsideProjectThreadIds$)
      : threadIdsOf(get(threads$));
  });
  // A filter applies to the chats inside Projects as it does to the rest.
  const projectThreads$ = computed(
    (get): readonly ChatThreadListStructureEntry[] => {
      const threads = get(allProjectThreads$);
      return filter === "all" ? threads : threads.filter(listed);
    },
  );
  const hideEmptyProjects = filter === "muted";
  const includeArchivedProjects = !unarchived;
  const rows$ = computed((get): readonly ChatThreadListRow[] => {
    return buildChatThreadListRows({
      projects: get(includeArchivedProjects ? projects$ : unarchivedProjects$),
      expandedProjectIds: get(expandedProjectIds$),
      projectThreads: get(projectThreads$),
      threadIds: get(threadIds$),
      hideEmptyProjects,
    });
  });
  const navigation$ = computed((get): ChatThreadNavigationList => {
    return buildChatThreadNavigationList({
      projects: get(projects$),
      rows: get(rows$),
      allProjectThreads: get(allProjectThreads$),
      allThreadIds: get(allOutsideProjectThreadIds$),
    });
  });
  const hasHiddenArchivedThreads$ = computed((get): boolean => {
    return (
      unarchived &&
      (get(projects$).some((project) => {
        return project.archived;
      }) ||
        get(allOutsideProjectThreads$).some((thread) => {
          return thread.archived;
        }))
    );
  });

  return {
    threads$,
    projectThreads$,
    rows$,
    navigation$,
    count$: computed((get): number => {
      return get(rows$).length;
    }),
    currentThreadListed$: computed((get): boolean => {
      const threadId = get(currentChatThreadId$);
      return threadId
        ? get(navigation$).listedKeys.includes(threadRowKey(threadId))
        : false;
    }),
    hasHiddenArchivedThreads$,
  };
}

// The unread list hides Projects without unread chats and offers every chat
// instead of explaining what it leaves out.
const notInbox$ = computed((): boolean => {
  return false;
});

// Indicators only affect the unread list.
// The Unread filter always includes archived threads, so an archived thread
// never hides an unread message.
function createUnreadChatThreadListSignals(): ChatThreadListSignals {
  const partition$ = computed(async (get) => {
    const projects = new Map(
      get(projects$).map((project) => {
        return [project.id, project];
      }),
    );
    const deletedProjectIds = get(deletedProjectIds$);
    const indicators = await get(chatThreadIndicators$);

    const unread = get(threadListStructure$).filter((thread) => {
      const projectId = effectiveProjectId(thread, deletedProjectIds);
      const project = projectId === null ? undefined : projects.get(projectId);
      const unreadAt = indicators.unreadAt[thread.id];
      return (
        indicators.threads[thread.id] === "unread" &&
        !project?.archived &&
        (!project?.lastArchivedAt ||
          (unreadAt !== undefined &&
            Date.parse(unreadAt) > Date.parse(project.lastArchivedAt)))
      );
    });
    const threads = sortChatThreads(
      unread.filter((thread) => {
        return effectiveProjectId(thread, deletedProjectIds) === null;
      }),
    );
    const projectThreads = sortChatThreads(
      unread.filter((thread) => {
        return effectiveProjectId(thread, deletedProjectIds) !== null;
      }),
    );
    return {
      threads,
      projectThreads,
      threadIds: threadIdsOf(threads),
    };
  });

  const threads$ = computed(async (get) => {
    return (await get(partition$)).threads;
  });
  const projectThreads$ = computed(async (get) => {
    return (await get(partition$)).projectThreads;
  });
  const rows$ = computed(async (get): Promise<readonly ChatThreadListRow[]> => {
    const expandedProjectIds = get(expandedProjectIds$);
    const projects = get(unarchivedProjects$);
    const { projectThreads, threadIds } = await get(partition$);
    return buildChatThreadListRows({
      projects,
      expandedProjectIds,
      projectThreads,
      threadIds,
      hideEmptyProjects: true,
    });
  });
  // Unread navigation keeps this snapshot for both ordering and eligibility.
  const navigation$ = computed(
    async (get): Promise<ChatThreadNavigationList> => {
      const projects = get(projects$);
      const [rows, { projectThreads, threadIds }] = await Promise.all([
        get(rows$),
        get(partition$),
      ]);
      return buildChatThreadNavigationList({
        projects,
        rows,
        allProjectThreads: projectThreads,
        allThreadIds: threadIds,
      });
    },
  );

  return {
    threads$,
    projectThreads$,
    rows$,
    navigation$,
    count$: computed(async (get): Promise<number> => {
      return (await get(rows$)).length;
    }),
    currentThreadListed$: computed(async (get): Promise<boolean> => {
      const threadId = get(currentChatThreadId$);
      return threadId
        ? (await get(navigation$)).listedKeys.includes(threadRowKey(threadId))
        : false;
    }),
    hasHiddenArchivedThreads$: notInbox$,
  };
}

const unarchivedChatThreadListSignals =
  createSyncChatThreadListSignals("unarchived");
const allChatThreadListSignals = createSyncChatThreadListSignals("all");
const mutedChatThreadListSignals = createSyncChatThreadListSignals("muted");
export const unreadChatThreadListSignals = createUnreadChatThreadListSignals();

export function chatThreadListForFilter(
  filter: ChatThreadFilter,
): ChatThreadListSignals {
  switch (filter) {
    case "unarchived": {
      return unarchivedChatThreadListSignals;
    }
    case "all": {
      return allChatThreadListSignals;
    }
    case "muted": {
      return mutedChatThreadListSignals;
    }
    case "unread": {
      return unreadChatThreadListSignals;
    }
  }
}

export const currentChatThreadList$ = computed((get): ChatThreadListSignals => {
  return chatThreadListForFilter(get(chatThreadFilter$));
});

async function resolveThreadIds(
  threads: Promise<readonly ChatThreadListStructureEntry[]>,
): Promise<readonly string[]> {
  return threadIdsOf(await threads);
}

export const currentChatThreadListIds$ = computed(
  (get): MaybeAsync<readonly string[]> => {
    const threads = get(get(currentChatThreadList$).threads$);
    return threads instanceof Promise
      ? resolveThreadIds(threads)
      : threadIdsOf(threads);
  },
);

// A filtered current chat still needs its position in the complete ordering so
// adjacent navigation can skip hidden chats.
export const currentChatThreadNavigationList$ = computed(
  (get): MaybeAsync<ChatThreadNavigationList> => {
    return get(get(currentChatThreadList$).navigation$);
  },
);
