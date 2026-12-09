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

const MAIL_DRAFT_BATCH_PAGE_SIZE = 20;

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
   * Each member's latest known provider and status for the chat card.
   * Reading it never requests individual drafts.
   */
  readonly cardSummary$: Computed<
    Promise<readonly Omit<MailDraftBatchMember, "mailDraftId">[]>
  >;
  readonly knownMembers$: Computed<readonly MailDraftBatchMember[]>;
  readonly rowById: ReadonlyMap<
    string,
    Computed<Promise<MailDraftBatchRow | null>>
  >;
  readonly rows$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly filtered$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly visibleLimit$: Computed<number>;
  readonly scrollEndRef$: ReturnType<typeof createBatchScrollEndRef>;
  readonly rowsRefs: Record<
    ThreadMailFilter,
    ReturnType<typeof createBatchRowsRef>
  >;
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
  readonly storedMembers$: State<readonly MailDraftBatchMember[]>;
}

function createMailDraftBatchRow(signals: MailDraftSignals) {
  let snapshot: MailDraft | null = null;
  return computed(async (get): Promise<MailDraftBatchRow | null> => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return null;
    }
    const attempt = get(signals.attempt$);
    const [draftResult, readyResult] = await Promise.allSettled([
      get(signals.draft$),
      get(signals.ready$),
    ] as const);
    const draft = draftResult.status === "fulfilled" ? draftResult.value : null;
    if (draft) {
      snapshot = draft;
    }
    return {
      mailDraftId: signals.mailDraftId,
      signals,
      draft,
      snapshot,
      status: draft?.status ?? null,
      ready: readyResult.status === "fulfilled" && readyResult.value,
      discardable:
        draft?.status === "draft" &&
        draft.detailAvailable &&
        draft.accessStatus !== "reconnect" &&
        attempt === "idle",
      readFailed: draftResult.status === "rejected",
      ...(draftResult.status === "rejected"
        ? { readError: draftResult.reason as unknown }
        : {}),
    };
  });
}

/**
 * Starts from stored membership. Provider reads and writes in this tab update
 * the corresponding member without waiting for other messages.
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
  const refreshMembers$ = computed(async (get) => {
    if (get(reloads$) === 0) {
      return;
    }
    const read = get(descriptor.readRemote$);
    const refreshedRows = get(refreshedRows$);
    if (!read) {
      throw new Error("Mail batch read owner is not initialized");
    }
    const client = get(apiClient$);
    // Provider reads can change the stored status before the card refreshes.
    await refreshedRows;
    await read(client);
  });
  const members = descriptor.drafts.map((signals, index) => {
    return computed((get): MailDraftBatchMember => {
      const member = get(descriptor.storedMembers$)[index];
      const known = get(signals.knownSummary$);
      if (
        member &&
        (!known ||
          (known.provider === member.provider &&
            known.status === member.status))
      ) {
        return member;
      }
      return {
        mailDraftId: signals.mailDraftId,
        provider: known?.provider ?? member?.provider ?? null,
        status: known === undefined ? (member?.status ?? null) : known.status,
      };
    });
  });
  const knownMembers$ = computed((get) => {
    return members.map((member$) => {
      return get(member$);
    });
  });
  const cardSummary$ = computed(async (get) => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return [];
    }
    await get(refreshMembers$);
    // The batch snapshot follows the detail reads. Only this tab's confirmed
    // writes take precedence over the refreshed server statuses on the card.
    const stored = get(descriptor.storedMembers$);
    return descriptor.drafts.map((signals, index) => {
      const member = stored[index];
      const written = get(signals.writtenDraft$);
      return {
        provider: written?.provider ?? member?.provider ?? null,
        status:
          written === null
            ? "deleted"
            : (written?.status ?? member?.status ?? null),
      };
    });
  });
  return { knownMembers$, cardSummary$ };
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
      // The viewport ref restores this filter's offset after the marker mounts.
      // A tall viewport can then append its next group without a scroll event.
      queueMicrotask(() => {
        if (!signal.aborted) {
          loadNearEnd();
        }
      });
    }),
  );
}

/** Restore this filter's scroll offset while keeping matching email rows mounted. */
function createBatchRowsRef() {
  let scrollTop = 0;
  return onRef(
    command((_, viewport: HTMLDivElement, signal: AbortSignal) => {
      viewport.scrollTop = scrollTop;
      viewport.addEventListener(
        "scroll",
        () => {
          scrollTop = viewport.scrollTop;
        },
        { passive: true, signal },
      );
    }),
  );
}

function createMailDraftBatchList(drafts: readonly MailDraftSignals[]) {
  const filter$ = state<ThreadMailFilter>("all");
  const visibleLimit$ = state(MAIL_DRAFT_BATCH_PAGE_SIZE);
  const rowById = new Map(
    drafts.map((signals) => {
      return [signals.mailDraftId, createMailDraftBatchRow(signals)] as const;
    }),
  );
  const rows$ = computed(async (get) => {
    const rows = await Promise.all(
      Array.from(rowById.values(), (row$) => {
        return get(row$);
      }),
    );
    return rows.filter((row) => {
      return row !== null;
    });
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
  return {
    rowById,
    rows$,
    filtered$,
    visibleLimit$: computed((get) => {
      return get(visibleLimit$);
    }),
    scrollEndRef$: createBatchScrollEndRef(visibleLimit$, drafts.length),
    rowsRefs: {
      all: createBatchRowsRef(),
      draft: createBatchRowsRef(),
      sent: createBatchRowsRef(),
    },
    filter$: computed((get) => {
      return get(filter$);
    }),
    setFilter$: command(({ set }, filter: ThreadMailFilter) => {
      set(filter$, filter);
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
    ...createMailDraftBatchCardSummary(descriptor, refreshedRows$),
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
      const storedMembers$ = state<readonly MailDraftBatchMember[]>([]);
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
            storedMembers$,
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
          let latestRead = 0;
          const read: ReadStoredBatch = async (client) => {
            const version = ++latestRead;
            signal.throwIfAborted();
            const response = await accept(
              client(mailContract).getBatch({
                params: { batchId },
                fetchOptions: { signal },
              }),
              [200, 404],
              signal,
            );
            const batch = response.status === 200 ? response.body : null;
            if (version === latestRead) {
              set(storedMembers$, batch?.drafts ?? []);
            }
            return batch;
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
