import { peopleContract } from "@okouai/api-contracts/client/people";
import type {
  PeopleListDetail,
  PeopleListRow,
  UpdatePeopleListRowInput,
} from "@okouai/api-contracts/contracts/people";
import {
  PEOPLE_LIST_PATH,
  parsePeopleListRefParams,
} from "@okouai/core/people-workspace";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
} from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { runChatActionCallback$ } from "./action-callback.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export type PeopleListFilterTab = "all" | "liked" | "selected" | "disliked";

export interface PeopleListSortState {
  readonly key: string;
  readonly direction: "asc" | "desc";
}

export interface PeopleListDescriptor {
  readonly listId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export interface PeopleListSignals extends PeopleListDescriptor {
  readonly threadId: string | null;
  readonly list$: Computed<Promise<PeopleListDetail | null>>;
  readonly busy$: Computed<boolean>;
  readonly error$: Computed<string | null>;
  readonly tab$: Computed<PeopleListFilterTab>;
  readonly search$: Computed<string>;
  readonly sort$: Computed<PeopleListSortState | null>;
  readonly expandedRowId$: Computed<string | null>;
  readonly notesDraftByRow$: Computed<Readonly<Record<string, string>>>;
  readonly savedNotesRowId$: Computed<string | null>;
  readonly setTab$: Command<void, [PeopleListFilterTab]>;
  readonly setSearch$: Command<void, [string]>;
  readonly toggleSort$: Command<void, [key: string]>;
  readonly toggleExpandedRow$: Command<void, [rowId: string]>;
  readonly setNotesDraft$: Command<void, [rowId: string, value: string]>;
  readonly markNotesSaved$: Command<void, [rowId: string]>;
  readonly updateRow$: Command<
    Promise<PeopleListRow | null>,
    [rowId: string, patch: UpdatePeopleListRowInput, signal: AbortSignal]
  >;
  readonly batchSelect$: Command<
    Promise<void>,
    [rowIds: readonly string[], isSelected: boolean, signal: AbortSignal]
  >;
  readonly sendThreadPrompt$: Command<
    Promise<boolean>,
    [prompt: string, signal: AbortSignal]
  >;
  readonly refresh$: Command<void, []>;
}

export type PeopleListCardSignalsRegistry = CardSignalsRegistry<
  PeopleListDescriptor,
  PeopleListSignals
>;

export function parsePeopleListUrl(
  link: TrustedPlatformLink,
): PeopleListDescriptor | null {
  const { url, value } = link;
  if (
    url.pathname !== PEOPLE_LIST_PATH ||
    url.username ||
    url.password
  ) {
    return null;
  }
  const listId = parsePeopleListRefParams(url.searchParams, url.hash);
  return listId === null
    ? null
    : { listId, originalUrl: value, href: `${url.pathname}${url.search}` };
}

function recomputeCounts(
  list: PeopleListDetail,
  rows: readonly PeopleListRow[],
): PeopleListDetail {
  let likedCount = 0;
  let dislikedCount = 0;
  let selectedCount = 0;
  let verifiedEmailCount = 0;
  for (const row of rows) {
    if (row.feedback === "liked") {
      likedCount += 1;
    } else if (row.feedback === "disliked") {
      dislikedCount += 1;
    }
    if (row.isSelected) {
      selectedCount += 1;
    }
    if (row.email !== null && row.emailStatus === "valid") {
      verifiedEmailCount += 1;
    }
  }
  return {
    ...list,
    totalCount: rows.length,
    likedCount,
    dislikedCount,
    selectedCount,
    verifiedEmailCount,
    rows: [...rows],
  };
}

function applyOptimisticRowPatch(
  row: PeopleListRow,
  patch: UpdatePeopleListRowInput,
): PeopleListRow {
  return {
    ...row,
    ...(patch.feedback !== undefined
      ? {
          feedback: patch.feedback,
          feedbackReason:
            patch.feedback !== "disliked" && patch.feedbackReason === undefined
              ? null
              : row.feedbackReason,
        }
      : {}),
    ...(patch.feedbackReason !== undefined
      ? { feedbackReason: patch.feedbackReason }
      : {}),
    ...(patch.isSelected !== undefined ? { isSelected: patch.isSelected } : {}),
    ...(patch.outreachStatus !== undefined
      ? { outreachStatus: patch.outreachStatus }
      : {}),
    ...(patch.userNotes !== undefined ? { userNotes: patch.userNotes } : {}),
  };
}

function createListUiSignals() {
  const tabState$ = state<PeopleListFilterTab>("all");
  const searchState$ = state("");
  const sortState$ = state<PeopleListSortState | null>(null);
  const expandedRowIdState$ = state<string | null>(null);
  const notesDraftByRowState$ = state<Record<string, string>>({});
  const savedNotesRowIdState$ = state<string | null>(null);

  return {
    tab$: computed((get) => {
      return get(tabState$);
    }),
    search$: computed((get) => {
      return get(searchState$);
    }),
    sort$: computed((get) => {
      return get(sortState$);
    }),
    expandedRowId$: computed((get) => {
      return get(expandedRowIdState$);
    }),
    notesDraftByRow$: computed((get) => {
      return get(notesDraftByRowState$);
    }),
    savedNotesRowId$: computed((get) => {
      return get(savedNotesRowIdState$);
    }),
    setTab$: command(({ set }, tab: PeopleListFilterTab) => {
      set(tabState$, tab);
    }),
    setSearch$: command(({ set }, query: string) => {
      set(searchState$, query);
    }),
    toggleSort$: command(({ set }, key: string) => {
      set(sortState$, (prev): PeopleListSortState | null => {
        if (!prev || prev.key !== key) {
          return { key, direction: "desc" };
        }
        return prev.direction === "desc" ? { key, direction: "asc" } : null;
      });
    }),
    toggleExpandedRow$: command(({ set }, rowId: string) => {
      set(expandedRowIdState$, (prev) => {
        return prev === rowId ? null : rowId;
      });
    }),
    setNotesDraft$: command(({ get, set }, rowId: string, value: string) => {
      set(notesDraftByRowState$, (prev) => {
        return { ...prev, [rowId]: value };
      });
      if (get(savedNotesRowIdState$) === rowId) {
        set(savedNotesRowIdState$, null);
      }
    }),
    markNotesSaved$: command(({ set }, rowId: string) => {
      set(savedNotesRowIdState$, rowId);
    }),
  };
}

function createSendThreadPromptCommand(deps: {
  readonly threadId: string | null;
  readonly list$: Computed<Promise<PeopleListDetail | null>>;
  readonly busyState$: ReturnType<typeof state<boolean>>;
  readonly errorState$: ReturnType<typeof state<string | null>>;
}) {
  const { threadId, list$, busyState$, errorState$ } = deps;
  return command(
    async ({ get, set }, prompt: string, signal: AbortSignal): Promise<boolean> => {
      const current = await get(list$);
      signal.throwIfAborted();
      const targetThreadId = threadId ?? current?.chatThreadId ?? null;
      if (!targetThreadId) {
        return false;
      }
      set(busyState$, true);
      set(errorState$, null);
      await set(
        runChatActionCallback$,
        { threadId: targetThreadId, callbackPrompt: prompt },
        signal,
      ).finally(() => {
        set(busyState$, false);
      });
      signal.throwIfAborted();
      return true;
    },
  );
}

function createListMutationCommands(deps: {
  readonly threadId: string | null;
  readonly list$: Computed<Promise<PeopleListDetail | null>>;
  readonly override$: ReturnType<typeof state<PeopleListDetail | null>>;
  readonly busyState$: ReturnType<typeof state<boolean>>;
  readonly errorState$: ReturnType<typeof state<string | null>>;
}) {
  const { list$, override$, errorState$ } = deps;

  const updateRow$ = command(
    async (
      { get, set },
      rowId: string,
      patch: UpdatePeopleListRowInput,
      signal: AbortSignal,
    ): Promise<PeopleListRow | null> => {
      const current = await get(list$);
      signal.throwIfAborted();
      if (!current) {
        return null;
      }
      set(errorState$, null);
      const optimisticRows = current.rows.map((row) => {
        return row.id === rowId ? applyOptimisticRowPatch(row, patch) : row;
      });
      set(override$, recomputeCounts(current, optimisticRows));

      const { body } = await accept(
        get(apiClient$)(peopleContract).updateRow({
          params: { listId: current.id, rowId },
          body: patch,
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      const latest = get(override$) ?? current;
      const confirmedRows = latest.rows.map((row) => {
        return row.id === rowId ? body.row : row;
      });
      set(override$, recomputeCounts(latest, confirmedRows));
      return body.row;
    },
  );

  const batchSelect$ = command(
    async (
      { get, set },
      rowIds: readonly string[],
      isSelected: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      if (rowIds.length === 0) {
        return;
      }
      const current = await get(list$);
      signal.throwIfAborted();
      if (!current) {
        return;
      }
      set(errorState$, null);
      const idSet = new Set(rowIds);
      const optimisticRows = current.rows.map((row) => {
        return idSet.has(row.id) ? { ...row, isSelected } : row;
      });
      set(override$, recomputeCounts(current, optimisticRows));

      await accept(
        get(apiClient$)(peopleContract).batchSelectRows({
          params: { listId: current.id },
          body: { rowIds: [...rowIds], isSelected },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    },
  );

  return {
    updateRow$,
    batchSelect$,
    sendThreadPrompt$: createSendThreadPromptCommand(deps),
  };
}

export function createPeopleListSignals(
  descriptor: PeopleListDescriptor,
  threadId: string | null,
): PeopleListSignals {
  const version$ = state(0);
  const override$ = state<PeopleListDetail | null>(null);
  const busyState$ = state(false);
  const errorState$ = state<string | null>(null);

  const fetched$ = computed(
    async (get): Promise<PeopleListDetail | null> => {
      get(version$);
      const result = await accept(
        get(apiClient$)(peopleContract).getList({
          params: { listId: descriptor.listId },
        }),
        [200, 404],
      );
      if (result.status === 404) {
        return null;
      }
      return result.body.list;
    },
  );

  const list$ = computed((get): Promise<PeopleListDetail | null> => {
    const overridden = get(override$);
    if (overridden !== null) {
      return Promise.resolve(overridden);
    }
    return get(fetched$);
  });

  const mutations = createListMutationCommands({
    threadId,
    list$,
    override$,
    busyState$,
    errorState$,
  });

  return {
    ...descriptor,
    threadId,
    list$,
    busy$: computed((get) => {
      return get(busyState$);
    }),
    error$: computed((get) => {
      return get(errorState$);
    }),
    ...createListUiSignals(),
    ...mutations,
    refresh$: command(({ set }) => {
      set(override$, null);
      set(version$, (v) => {
        return v + 1;
      });
    }),
  };
}

export function createPeopleListCardSignalsRegistry(
  threadId: string,
): PeopleListCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor) => {
      return descriptor.listId;
    },
    (descriptor) => {
      return createPeopleListSignals(descriptor, threadId);
    },
  );
}
