import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  MailDraft,
  MailDraftBatchMember,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mailDraftBatchRefUrl } from "@okouai/core/mail-draft-batch";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { detach, onRef, Reason } from "../utils.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";

import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type {
  MailDraftCardSignalsRegistry,
  MailDraftSignals,
} from "./mail-draft.ts";
import {
  mailDraftBatchDescriptor,
  type MailDraftBatchDescriptor,
} from "./mail-draft-batch-url.ts";

import {
  createMailBulkSignals,
  createMailSelectionSignals,
  type MailConfirmation,
  type MailResult,
  type MailSelectionItem,
  type ThreadMailAction,
  type ThreadMailFilter,
} from "./thread-mail.ts";

export const MAIL_DRAFT_BATCH_PAGE_SIZE = 20;

export interface MailDraftBatchRow extends MailSelectionItem {
  readonly signals: MailDraftSignals;
  readonly draft: MailDraft | null;
  /**
   * The last draft this row could read. A confirmed discard clears `draft`;
   * the row keeps showing who the email was for instead of an empty subject.
   * Display only: selection and actions read `draft`.
   */
  readonly snapshot: MailDraft | null;
  readonly ready: boolean;
  readonly discardable: boolean;
  readonly readFailed: boolean;
  readonly readError?: unknown;
}

type BatchSelection = ReturnType<
  typeof createMailSelectionSignals<MailDraftBatchRow>
>;
type BatchBulk = ReturnType<typeof createMailBulkSignals<MailDraftBatchRow>>;

export interface MailDraftBatchSignals
  extends
    MailDraftBatchDescriptor,
    Pick<
      BatchSelection,
      "filteredDrafts$" | "selectedDrafts$" | "select$" | "selectAll$"
    >,
    BatchBulk {
  readonly threadId: string | undefined;
  readonly drafts: readonly MailDraftSignals[];
  /**
   * Each member's provider and status for the chat card, from the batch read
   * and this tab's own writes. Never reads an individual draft.
   */
  readonly cardSummary$: Computed<
    Promise<readonly Omit<MailDraftBatchMember, "mailDraftId">[]>
  >;
  readonly rows$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly filtered$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly visible$: Computed<
    Promise<{
      readonly rows: readonly MailDraftBatchRow[];
      readonly hasMore: boolean;
    }>
  >;
  readonly scrollEndRef$: ReturnType<typeof createBatchScrollEndRef>;
  readonly rowsRef$: ReturnType<typeof createBatchRowsRef>;
  readonly selected$: Computed<ReadonlySet<string>>;
  readonly filter$: Computed<ThreadMailFilter>;
  readonly setFilter$: Command<void, [ThreadMailFilter]>;
  readonly expanded$: Computed<ReadonlySet<string>>;
  readonly expand$: Command<void, [string, boolean]>;
  readonly expandAll$: Command<Promise<void>, [boolean, AbortSignal]>;
  readonly prepareRow$: Command<
    Promise<void>,
    [ThreadMailAction, string, AbortSignal]
  >;
  readonly result$: Computed<MailResult | null>;
  readonly refresh$: Command<void, []>;
  readonly initializeSelection$: Command<Promise<void>, [AbortSignal]>;
}

export interface MailDraftBatchLinkSignals {
  readonly batch$: Computed<Promise<MailDraftBatchSignals | null> | null>;
}

export interface MailDraftBatchCardSignalsRegistry {
  readonly values$: Computed<readonly MailDraftBatchSignals[]>;
  readonly registerLink$: Command<MailDraftBatchLinkSignals, [string]>;
  readonly resolve$: Command<
    Promise<MailDraftBatchSignals | null>,
    [string, AbortSignal]
  >;
  readonly subscribe$: Command<void, [AbortSignal]>;
}

type ReadStoredBatch = (
  client: ApiClientFactory,
) => Promise<StoredMailDraftBatch | null>;

interface BatchRegistration extends MailDraftBatchDescriptor {
  readonly drafts: readonly MailDraftSignals[];
  readonly readRemote$: State<ReadStoredBatch | null>;
}

function createMailDraftBatchRows(drafts: readonly MailDraftSignals[]) {
  const snapshots = new Map<string, MailDraft>();
  return computed(async (get): Promise<readonly MailDraftBatchRow[]> => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return [];
    }
    const reads = drafts.map((signals) => {
      // Subscribe to the shared per-ID attempt as well as its resource. An
      // unresolved write remains blocked even if readback still says draft.
      const attempt = get(signals.attempt$);
      return {
        signals,
        attempt,
        draft: get(signals.draft$),
        ready: get(signals.ready$),
      };
    });
    return await Promise.all(
      reads.map(async ({ signals, attempt, draft, ready }) => {
        const [draftResult, readyResult] = await Promise.allSettled([
          draft,
          ready,
        ] as const);
        const value =
          draftResult.status === "fulfilled" ? draftResult.value : null;
        if (value) {
          snapshots.set(signals.mailDraftId, value);
        }
        return {
          mailDraftId: signals.mailDraftId,
          signals,
          draft: value,
          snapshot: value ?? snapshots.get(signals.mailDraftId) ?? null,
          status: value?.status ?? null,
          ready: readyResult.status === "fulfilled" && readyResult.value,
          discardable:
            value?.status === "draft" &&
            value.detailAvailable &&
            value.accessStatus !== "reconnect" &&
            attempt === "idle",
          readFailed: draftResult.status === "rejected",
          ...(draftResult.status === "rejected"
            ? { readError: draftResult.reason as unknown }
            : {}),
        };
      }),
    );
  });
}

/**
 * Starts from the statuses read with the batch. A member's write in this tab
 * shows at once; any reload of a member (realtime change, connector change or
 * opening the review) re-reads the batch in one request.
 */
function createMailDraftBatchCardSummary(
  descriptor: BatchRegistration,
  refreshedRows$: State<Promise<readonly MailDraftBatchRow[]> | null>,
) {
  const reloads$ = computed((get) => {
    return descriptor.drafts.reduce((total, signals) => {
      return total + get(signals.reloadVersion$);
    }, 0);
  });
  const stored$ = computed(
    async (get): Promise<readonly MailDraftBatchMember[]> => {
      if (get(reloads$) === 0) {
        return descriptor.members;
      }
      const read = get(descriptor.readRemote$);
      const refreshedRows = get(refreshedRows$);
      if (!read) {
        throw new Error("Mail batch read owner is not initialized");
      }
      const client = get(apiClient$);
      // A review's provider reads can change the stored status. Wait for
      // those already-started reads before taking the new card snapshot.
      if (refreshedRows) {
        await refreshedRows;
      }
      const batch = await read(client);
      return (
        batch?.drafts ??
        descriptor.members.map((member) => {
          return { ...member, provider: null, status: null };
        })
      );
    },
  );
  return computed(async (get) => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return [];
    }
    const written = descriptor.drafts.map((signals) => {
      return get(signals.writtenDraft$);
    });
    const stored = new Map(
      (await get(stored$)).map((member) => {
        return [member.mailDraftId, member] as const;
      }),
    );
    return descriptor.drafts.map((signals, index) => {
      const local = written[index];
      const member = stored.get(signals.mailDraftId);
      if (local) {
        return { provider: local.provider, status: local.status };
      }
      return {
        provider: member?.provider ?? null,
        status: local === null ? "deleted" : (member?.status ?? null),
      };
    });
  });
}

function createMailDraftBatchExpansion(
  mailDraftIds: readonly string[],
  filtered$: Computed<Promise<readonly MailDraftBatchRow[]>>,
) {
  const expanded$ = state<ReadonlySet<string>>(new Set());
  const expand$ = command(
    ({ get, set }, mailDraftId: string, expanded: boolean) => {
      if (!mailDraftIds.includes(mailDraftId)) {
        return;
      }
      const next = new Set(get(expanded$));
      if (expanded) {
        next.add(mailDraftId);
      } else {
        next.delete(mailDraftId);
      }
      set(expanded$, next);
    },
  );
  const expandAll$ = command(
    async ({ get, set }, expanded: boolean, signal: AbortSignal) => {
      const rows = await get(filtered$);
      signal.throwIfAborted();
      const next = new Set(get(expanded$));
      for (const row of rows) {
        if (expanded) {
          next.add(row.mailDraftId);
        } else {
          next.delete(row.mailDraftId);
        }
      }
      set(expanded$, next);
    },
  );
  return {
    expanded$: computed((get) => {
      return get(expanded$);
    }),
    expand$,
    expandAll$,
  };
}

function createBatchScrollEndRef(
  visibleLimit$: State<number>,
  batchSize: number,
) {
  return onRef(
    command(({ get, set }, marker: HTMLDivElement, signal: AbortSignal) => {
      const viewport = marker.parentElement;
      if (!viewport) {
        return;
      }
      const limit = get(visibleLimit$);
      const loadNearEnd = () => {
        const height = viewport.clientHeight;
        const remaining = viewport.scrollHeight - viewport.scrollTop - height;
        if (height > 0 && remaining <= 160 && get(visibleLimit$) === limit) {
          set(
            visibleLimit$,
            Math.min(batchSize, limit + MAIL_DRAFT_BATCH_PAGE_SIZE),
          );
        }
      };
      viewport.addEventListener("scroll", loadNearEnd, {
        passive: true,
        signal,
      });
      window.addEventListener("resize", loadNearEnd, { signal });
      // A tall viewport may fit the entire first group without producing a scroll event.
      loadNearEnd();
    }),
  );
}

/**
 * Each filter returns to where it was left; a first visit starts at the top.
 * The list element mounts only once rows render, so the restored offset is
 * applied against real content rather than a loading placeholder.
 */
function createBatchRowsRef(filter$: State<ThreadMailFilter>) {
  const scrollPositions = new Map<ThreadMailFilter, number>();
  return onRef(
    command(({ get }, list: HTMLDivElement, signal: AbortSignal) => {
      const viewport = list.parentElement;
      if (!viewport) {
        return;
      }
      const filter = get(filter$);
      viewport.scrollTop = scrollPositions.get(filter) ?? 0;
      viewport.addEventListener(
        "scroll",
        () => {
          scrollPositions.set(filter, viewport.scrollTop);
        },
        { passive: true, signal },
      );
    }),
  );
}

function createMailDraftBatchList(drafts: readonly MailDraftSignals[]) {
  const filter$ = state<ThreadMailFilter>("all");
  const visibleLimit$ = state(MAIL_DRAFT_BATCH_PAGE_SIZE);
  const pages = Array.from(
    { length: Math.ceil(drafts.length / MAIL_DRAFT_BATCH_PAGE_SIZE) },
    (_, index) => {
      const start = index * MAIL_DRAFT_BATCH_PAGE_SIZE;
      return createMailDraftBatchRows(
        drafts.slice(start, start + MAIL_DRAFT_BATCH_PAGE_SIZE),
      );
    },
  );
  const rows$ = computed(async (get) => {
    const groups = await Promise.all(
      pages.map((page) => {
        return get(page);
      }),
    );
    return groups.flat();
  });
  const filtered$ = computed(async (get) => {
    const filter = get(filter$);
    const rows = await get(rows$);
    return filter === "all"
      ? rows
      : rows.filter((row) => {
          return row.status === filter;
        });
  });
  const visible$ = computed(async (get) => {
    const limit = get(visibleLimit$);
    if (get(filter$) === "all") {
      // Known membership lets the first group render while later drafts are still loading.
      const visiblePages = pages.slice(
        0,
        Math.ceil(limit / MAIL_DRAFT_BATCH_PAGE_SIZE),
      );
      const groups = await Promise.all(
        visiblePages.map((page) => {
          return get(page);
        }),
      );
      return { rows: groups.flat(), hasMore: limit < drafts.length };
    }
    const filtered = await get(filtered$);
    return { rows: filtered.slice(0, limit), hasMore: limit < filtered.length };
  });
  return {
    rows$,
    filtered$,
    visible$,
    scrollEndRef$: createBatchScrollEndRef(visibleLimit$, drafts.length),
    rowsRef$: createBatchRowsRef(filter$),
    filter$: computed((get) => {
      return get(filter$);
    }),
    setFilter$: command(({ set }, filter: ThreadMailFilter) => {
      set(filter$, filter);
      set(visibleLimit$, MAIL_DRAFT_BATCH_PAGE_SIZE);
    }),
  };
}

function createMailDraftBatchSignals(
  descriptor: BatchRegistration,
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchSignals {
  const { drafts } = descriptor;
  const list = createMailDraftBatchList(drafts);
  const initialSelection = new Set<string>();
  const pending$ = state<MailConfirmation<MailDraftBatchRow> | null>(null);
  const result$ = state<MailResult | null>(null);
  const refreshedRows$ = state<Promise<readonly MailDraftBatchRow[]> | null>(
    null,
  );
  const refresh$ = command(({ get, set }) => {
    for (const signals of drafts) {
      set(signals.reloadDraft$);
    }
    set(refreshedRows$, get(list.rows$));
  });
  const selection = createMailSelectionSignals(
    list.rows$,
    list.filtered$,
    pending$,
    result$,
    initialSelection,
  );
  const bulk = createMailBulkSignals(
    registry,
    selection,
    refresh$,
    pending$,
    result$,
  );
  const initializeSelection$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      if (get(selection.selected$) !== initialSelection) {
        return;
      }
      // An interrupted first open can retry. A later open or a manual choice
      // replaces the initial set and takes precedence over this pending read.
      const rows = await get(list.rows$);
      signal.throwIfAborted();
      if (
        get(selection.selected$) !== initialSelection ||
        get(pending$) !== null
      ) {
        return;
      }
      set(
        selection.selected$,
        new Set(
          rows
            .filter((row) => {
              return row.ready;
            })
            .map((row) => {
              return row.mailDraftId;
            }),
        ),
      );
    },
  );
  const prepareRow$ = command(
    async (
      { set },
      action: ThreadMailAction,
      mailDraftId: string,
      signal: AbortSignal,
    ) => {
      await set(bulk.prepareMails$, action, [mailDraftId], signal);
    },
  );
  return {
    batchId: descriptor.batchId,
    mailDraftIds: descriptor.mailDraftIds,
    members: descriptor.members,
    title: descriptor.title,
    originalUrl: descriptor.originalUrl,
    href: descriptor.href,
    threadId,
    drafts,
    cardSummary$: createMailDraftBatchCardSummary(descriptor, refreshedRows$),
    ...list,
    ...selection,
    selected$: computed((get) => {
      return get(selection.selected$);
    }),
    ...bulk,
    confirm$: command(async ({ get, set }, signal: AbortSignal) => {
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (!features[FeatureSwitchKey.MailBatchSend]) {
        set(bulk.cancel$);
        return;
      }
      await set(bulk.confirm$, signal);
    }),
    ...createMailDraftBatchExpansion(descriptor.mailDraftIds, list.filtered$),
    prepareRow$,
    initializeSelection$,
    result$: computed((get) => {
      return get(result$);
    }),
    refresh$,
  };
}

export function createMailDraftBatchCardSignalsRegistry(
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchCardSignalsRegistry {
  const batches = createCardSignalsRegistry(
    (descriptor: BatchRegistration) => {
      return descriptor.batchId;
    },
    (descriptor) => {
      return createMailDraftBatchSignals(descriptor, threadId, registry);
    },
  );
  const links = createCardSignalsRegistry(
    (batchId: string) => {
      return batchId;
    },
    (batchId) => {
      const readRemote$ = state<ReadStoredBatch | null>(null);
      const pending$ = state<Promise<MailDraftBatchSignals | null> | null>(
        null,
      );
      const load$ = command(
        async ({ get, set }, read: ReadStoredBatch, signal: AbortSignal) => {
          const existing = get(batches.values$).find((batch) => {
            return batch.batchId === batchId;
          });
          if (existing) {
            return existing;
          }
          const batch = await read(get(apiClient$));
          signal.throwIfAborted();
          if (!batch) {
            return null;
          }
          const url = mailDraftBatchRefUrl(window.location.origin, batchId);
          const descriptor = mailDraftBatchDescriptor(
            batchId,
            batch,
            url.href,
            `${url.pathname}${url.search}`,
          );
          const drafts = descriptor.mailDraftIds.map((mailDraftId) => {
            const href = `/mail/drafts/${mailDraftId}`;
            return set(registry.register$, {
              mailDraftId,
              href,
              originalUrl: new URL(href, window.location.origin).href,
            });
          });
          const signals = set(batches.register$, {
            ...descriptor,
            drafts,
            readRemote$,
          });
          set(registry.subscribe$, signal);
          return signals;
        },
      );
      return {
        batch$: computed((get) => {
          return get(pending$);
        }),
        subscribe$: command(({ set }, signal: AbortSignal) => {
          const read: ReadStoredBatch = async (client) => {
            signal.throwIfAborted();
            const response = await accept(
              client(mailContract).getBatch({
                params: { batchId },
                fetchOptions: { signal },
              }),
              [200, 404],
              signal,
            );
            return response.status === 200 ? response.body : null;
          };
          set(readRemote$, () => {
            return read;
          });
          const pending = set(load$, read, signal);
          set(pending$, pending);
          detach(pending, Reason.Daemon, "Read stored mail batch");
        }),
      };
    },
    (link) => {
      return link.subscribe$;
    },
  );
  const subscribe$ = command(({ set }, signal: AbortSignal) => {
    set(registry.subscribe$, signal);
    set(links.subscribe$, signal);
  });
  return {
    values$: batches.values$,
    registerLink$: links.register$,
    resolve$: command(
      async ({ get, set }, batchId: string, signal: AbortSignal) => {
        signal.throwIfAborted();
        const link = set(links.register$, batchId);
        set(subscribe$, signal);
        const batch = await get(link.batch$);
        signal.throwIfAborted();
        return batch;
      },
    ),
    subscribe$,
  };
}
