import { gmailBatchSelection } from "./gmail-batch-selection.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type {
  MailDraftBatchMember,
  MailDraftStatus,
  MailProvider,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import { mailDraftBatchRefUrl } from "@okouai/core/mail-draft-batch";

import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import {
  createDeferredPromise,
  detach,
  onRef,
  Reason,
  resetSignal,
  throwIfAbort,
} from "../utils.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";

import {
  createMailReviewReader,
  type MailReviewReader,
} from "./mail-draft-review.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import {
  isMailConnectorChange,
  isMailDraftReady,
  parseMailDraftChangedId,
  type MailDraftCardSignalsRegistry,
  type MailDraftOutcome,
  type MailReads,
  type MailDraftSignals,
} from "./mail-draft.ts";
import {
  createMailBulkSignals,
  type MailBulkSelectionAdapter,
  type MailConfirmation,
  type MailResult,
  type MailSelectionItem,
  type ThreadMailAction,
  type ThreadMailFilter,
} from "./thread-mail.ts";

const MAIL_DRAFT_BATCH_PAGE_SIZE = 20;

// A completed read can return null for a missing draft. Only undefined is idle.
export const idleBatchDetail$ = computed(() => {
  return undefined;
});

// Bounded session-scoped presentation cache so switching back to a chat keeps
// showing the previous batch card while `getBatch` revalidates in the background.
const MAX_RECENT_BATCH_PREVIEWS = 32;
const recentBatchPreviews$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  const entries$ = state<
    readonly { id: string; preview: MailDraftBatchCardPreview }[]
  >([]);
  const remember$ = command(
    ({ get, set }, batchId: string, batch: StoredMailDraftBatch | null) => {
      const entries = get(entries$).filter((entry) => {
        return entry.id !== batchId;
      });
      if (batch) {
        entries.push({
          id: batchId,
          preview: mailDraftBatchCardPreview(batch.title, batch.drafts),
        });
      }
      set(entries$, entries.slice(-MAX_RECENT_BATCH_PREVIEWS));
    },
  );
  return {
    entries$: computed((get) => {
      return get(entries$);
    }),
    remember$,
  };
});

export interface MailDraftBatchCardPreview {
  readonly title: string;
  readonly count: number;
  readonly provider: MailProvider | null;
  readonly drafts: number;
  readonly queued: number;
  readonly sent: number;
  /** Sent members with at least one bounced recipient. */
  readonly bounced: number;
}

type MemberStatus = Pick<
  MailDraftBatchMember,
  "provider" | "status" | "bounced"
>;

function mailDraftBatchCardPreview(
  title: string,
  members: readonly MemberStatus[],
): MailDraftBatchCardPreview {
  let provider = members[0]?.provider ?? null;
  const counts = { draft: 0, queued: 0, sent: 0 };
  let bounced = 0;
  for (const row of members) {
    if (row.provider !== provider) {
      provider = null;
    }
    if (row.bounced) {
      bounced++;
    }
    const { status } = row;
    if (status === "draft" || status === "queued" || status === "sent") {
      counts[status]++;
    }
  }
  return {
    title,
    bounced,
    count: members.length,
    provider,
    drafts: counts.draft,
    queued: counts.queued,
    sent: counts.sent,
  };
}

export interface MailDraftBatchRow extends MailSelectionItem {
  readonly signals: MailDraftSignals;
  readonly draft: MailReviewDraft | null;
  /**
   * The last draft this row could read. A confirmed discard clears `draft`;
   * the row keeps showing who the email was for instead of an empty subject.
   * Display only: selection and actions read `draft`.
   */
  readonly snapshot: MailReviewDraft | null;
  readonly ready: boolean;
  readonly discardable: boolean;
  readonly readFailed: boolean;
}

export type BatchSelectionPolicy =
  | {
      readonly mode: "initial";
      readonly overrides: ReadonlyMap<string, boolean>;
    }
  | { readonly mode: "all"; readonly deselected: ReadonlySet<string> }
  | { readonly mode: "none"; readonly selected: ReadonlySet<string> };

export function isBatchRowSelected(
  mailDraftId: string,
  ready: boolean,
  policy: BatchSelectionPolicy,
  initialSelection: ReadonlySet<string> | undefined,
): boolean {
  if (!ready) {
    return false;
  }
  if (policy.mode === "all") {
    return !policy.deselected.has(mailDraftId);
  }
  if (policy.mode === "none") {
    return policy.selected.has(mailDraftId);
  }
  if (policy.overrides.has(mailDraftId)) {
    return policy.overrides.get(mailDraftId)!;
  }
  return initialSelection ? initialSelection.has(mailDraftId) : false;
}

function updateSelection(
  policy: BatchSelectionPolicy,
  ids: readonly string[],
  checked: boolean,
): BatchSelectionPolicy {
  if (policy.mode === "initial") {
    const overrides = new Map(policy.overrides);
    for (const id of ids) {
      overrides.set(id, checked);
    }
    return { mode: "initial", overrides };
  }
  const all = policy.mode === "all";
  const exceptions = new Set(all ? policy.deselected : policy.selected);
  for (const id of ids) {
    if (checked === all) {
      exceptions.delete(id);
    } else {
      exceptions.add(id);
    }
  }
  return all
    ? { mode: "all", deselected: exceptions }
    : { mode: "none", selected: exceptions };
}

type BatchBulk = ReturnType<typeof createMailBulkSignals<MailDraftBatchRow>>;

export interface MailDraftBatchSignals extends BatchBulk {
  readonly batchId: string;
  readonly originalUrl: string;
  readonly href: string;
  readonly threadId: string | undefined;
  /** Pure async read of `GET /api/mail/batches/:batchId`. */
  readonly storedBatch$: Computed<Promise<StoredMailDraftBatch | null>>;
  /** Pure derived card preview from `storedBatch$`. */
  readonly cardSummary$: Computed<Promise<MailDraftBatchCardPreview | null>>;
  /** Last preview from this session, shown while revalidating after chat switch. */
  readonly cachedPreview$: Computed<MailDraftBatchCardPreview | undefined>;
  /** Registered member drafts once the batch panel has been prepared. */
  readonly memberDrafts$: Computed<readonly MailDraftSignals[]>;
  /** Streamed per-draft status updates as NDJSON review items arrive. */
  readonly reviewStatuses$: Computed<
    ReadonlyMap<string, MailDraftStatus | null>
  >;
  readonly rowById$: Computed<
    ReadonlyMap<string, Computed<Promise<MailDraftBatchRow | null>>>
  >;
  readonly rows$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly selectionPolicy$: Computed<BatchSelectionPolicy>;
  readonly initialSelection$: Computed<Promise<ReadonlySet<string>>>;
  readonly selectedDrafts$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly select$: Command<Promise<void>, [string, boolean, AbortSignal]>;
  readonly selectAll$: Command<Promise<void>, [boolean, AbortSignal]>;
  readonly visibleLimit$: Computed<number>;
  readonly scrollEndRef$: ReturnType<typeof createBatchScrollEndRef>;
  readonly rowsRefs: Record<
    ThreadMailFilter,
    ReturnType<typeof createBatchRowsRef>
  >;
  readonly filter$: Computed<ThreadMailFilter>;
  readonly setFilter$: Command<void, [ThreadMailFilter]>;
  readonly expanded$: Computed<ReadonlySet<string>>;
  readonly expand$: Command<void, [readonly string[], boolean]>;
  readonly prepareRow$: Command<
    Promise<void>,
    [ThreadMailAction, string, AbortSignal]
  >;
  readonly result$: Computed<MailResult | null>;
  /** Load stored batch membership and register member drafts on demand. */
  readonly preparePanel$: Command<
    Promise<StoredMailDraftBatch | null>,
    [boolean, AbortSignal]
  >;
  /** Reload the batch summary (`GET /api/mail/batches/:batchId`). */
  readonly reloadBatch$: Command<void, []>;
  /** Reload the batch summary only if `mailDraftId` belongs to this batch (or membership is not loaded yet). */
  readonly reloadIfMember$: Command<void, [string]>;
  /** Reload the streaming review + batch summary. */
  readonly refresh$: Command<void, [AbortSignal]>;
  /** Commit a validated preview while the card is in the transcript window. */
  readonly syncPreview$: Command<void, [AbortSignal | null]>;
}

export interface MailDraftBatchCardSignalsRegistry {
  readonly values$: Computed<readonly MailDraftBatchSignals[]>;
  readonly register$: Command<MailDraftBatchSignals, [string]>;
  readonly subscribe$: Command<void, [AbortSignal]>;
}

function resolveBatchRowStatus(
  outcome: MailDraftOutcome | null,
  draft: MailReviewDraft | null,
): MailDraftStatus | null {
  if (outcome === "deleted") {
    return "deleted";
  }
  if (outcome === "queued" && draft?.status === "draft") {
    return "queued";
  }
  return draft?.status ?? null;
}

function buildBatchRow(
  signals: MailDraftSignals,
  outcome: MailDraftOutcome | null,
  draft: MailReviewDraft | null,
  snapshot: MailReviewDraft | null,
  readFailed = false,
): MailDraftBatchRow {
  const locked =
    outcome === "unknown" || outcome === "queued" || outcome === "deleted";
  return {
    mailDraftId: signals.mailDraftId,
    signals,
    draft,
    snapshot,
    status: resolveBatchRowStatus(outcome, draft),
    ready: !locked && isMailDraftReady(draft),
    discardable:
      !locked &&
      draft?.status === "draft" &&
      draft.detailAvailable &&
      draft.accessStatus !== "reconnect",
    readFailed,
  };
}

function createMailDraftBatchRow(
  signals: MailDraftSignals,
  reviewReader$: Computed<MailReviewReader | null>,
) {
  const lastDraft$ = state<MailReviewDraft | null>(null);
  const snapshot$ = command(({ set }, draft: MailReviewDraft) => {
    set(lastDraft$, draft);
  });
  const row$ = computed(async (get): Promise<MailDraftBatchRow | null> => {
    // A confirmed send updates draft versions and replaces the review reader
    // in the same turn. Read both together to avoid fetching each draft body.
    await Promise.resolve();
    const outcome = get(signals.outcome$);
    const version = get(signals.reloadVersion$);
    const review = get(reviewReader$);
    if (review === null) {
      return null;
    }
    const readPromise =
      version !== (review.versions.get(signals.mailDraftId) ?? 0)
        ? get(signals.draft$)
        : review.read(signals.mailDraftId);
    const draft = await readPromise;
    return buildBatchRow(signals, outcome, draft, draft ?? get(lastDraft$));
  });
  const failedRow$ = computed((get) => {
    // The last snapshot can still label a row, never authorize an action.
    return buildBatchRow(
      signals,
      get(signals.outcome$),
      null,
      get(lastDraft$),
      true,
    );
  });
  return { row$, snapshot$, failedRow$ };
}

function createBatchScrollEndRef(
  visibleLimit$: State<number>,
  memberDrafts$: Computed<readonly MailDraftSignals[]>,
) {
  return onRef(
    command(({ get, set }, marker: HTMLDivElement, signal: AbortSignal) => {
      const viewport = marker.parentElement;
      if (!viewport) {
        return;
      }
      const batchSize = get(memberDrafts$).length;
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
  const scrollTop$ = state(0);
  return onRef(
    command(({ get, set }, viewport: HTMLDivElement, signal: AbortSignal) => {
      viewport.scrollTop = get(scrollTop$);
      viewport.addEventListener(
        "scroll",
        () => {
          set(scrollTop$, viewport.scrollTop);
        },
        { passive: true, signal },
      );
    }),
  );
}

function createBatchPreview(
  storedBatch$: MailDraftBatchSignals["storedBatch$"],
  commitBatch$: Command<void, [StoredMailDraftBatch | null]>,
) {
  const preview$ = state<{
    readonly owner: AbortSignal;
    readonly result: Promise<MailDraftBatchCardPreview | null>;
  } | null>(null);
  const resetPreview$ = resetSignal();
  const readPreview$ = command(async ({ get, set }, signal: AbortSignal) => {
    const request = get(storedBatch$);
    const batch = await request;
    signal.throwIfAborted();
    if (request === get(storedBatch$)) {
      set(commitBatch$, batch);
    }
    return batch ? mailDraftBatchCardPreview(batch.title, batch.drafts) : null;
  });
  const syncPreview$ = command(({ set }, owner: AbortSignal | null) => {
    if (!owner) {
      set(resetPreview$);
      set(preview$, null);
      return;
    }
    const signal = set(resetPreview$, owner);
    const result = createDeferredPromise<MailDraftBatchCardPreview | null>(
      { rejection: "owner" },
      signal,
    );
    result.resolve(set(readPreview$, signal));
    set(preview$, { owner, result: result.promise });
  });
  const cardSummary$ = computed((get) => {
    return get(preview$)?.result ?? Promise.resolve(null);
  });
  const refreshPreview$ = command(({ get, set }) => {
    const preview = get(preview$);
    if (preview) {
      set(syncPreview$, preview.owner);
    }
  });
  return { refreshPreview$, syncPreview$, cardSummary$ };
}

function createBatchSummarySignals(
  batchId: string,
  reads$: Computed<MailReads>,
) {
  const batchReloadVersion$ = state(0);
  const membership$ = computed((get) => {
    get(authenticatedSessionKey$);
    get(rootVersion$);
    const statuses$ = state<ReadonlyMap<string, MailDraftStatus | null> | null>(
      null,
    );
    const recordMembers$ = command(
      ({ set }, batch: StoredMailDraftBatch | null) => {
        set(
          statuses$,
          new Map(
            batch?.drafts.map((draft) => {
              return [draft.mailDraftId.toLowerCase(), draft.status] as const;
            }),
          ),
        );
      },
    );
    return {
      statuses$: computed((get) => {
        return get(statuses$);
      }),
      recordMembers$,
    };
  });
  // The read signal identifies the session. Updating its statuses must not restart a batch read.
  const members$ = computed((get) => {
    return get(membership$).statuses$;
  });
  const storedBatch$ = computed((get): Promise<StoredMailDraftBatch | null> => {
    get(batchReloadVersion$);
    get(members$);
    const reads = get(reads$);
    return reads.batch(batchId, reads.recoverAccess);
  });
  const cachedPreview$ = computed((get) => {
    return get(get(recentBatchPreviews$).entries$).find((entry) => {
      return entry.id === batchId;
    })?.preview;
  });

  const commitBatch$ = command(
    ({ get, set }, batch: StoredMailDraftBatch | null) => {
      set(get(membership$).recordMembers$, batch);
      set(get(recentBatchPreviews$).remember$, batchId, batch);
    },
  );

  const invalidations = new Set<() => void>();
  const readBatch$ = command(async ({ get, set }, signal: AbortSignal) => {
    const owner = get(members$);
    // A notice can replace the read while restoring the sidebar from the URL.
    // Follow the replacement in this session, including when the old read fails.
    while (true) {
      const request = get(storedBatch$);
      const changed = createDeferredPromise<null>(signal);
      const invalidate = () => {
        if (!changed.settled()) {
          changed.resolve(null);
        }
      };
      invalidations.add(invalidate);
      const batch = await Promise.race([request, changed.promise]).finally(
        () => {
          invalidations.delete(invalidate);
          invalidate();
        },
      );
      signal.throwIfAborted();
      if (get(members$) !== owner) {
        return null;
      }
      if (get(storedBatch$) !== request) {
        continue;
      }
      set(commitBatch$, batch);
      return batch;
    }
  });

  const { refreshPreview$, syncPreview$, cardSummary$ } = createBatchPreview(
    storedBatch$,
    commitBatch$,
  );
  const reloadBatch$ = command(({ set }) => {
    set(batchReloadVersion$, (version) => {
      return version + 1;
    });
    for (const invalidate of invalidations) {
      invalidate();
    }
    set(refreshPreview$);
  });

  const reloadIfMember$ = command(({ get, set }, mailDraftId: string) => {
    const knownMembers = get(get(members$));
    if (knownMembers === null || knownMembers.has(mailDraftId.toLowerCase())) {
      set(reloadBatch$);
    }
  });

  return {
    card: {
      storedBatch$,
      cardSummary$,
      cachedPreview$,
      syncPreview$,
      reloadBatch$,
      reloadIfMember$,
    },
    readBatch$,
    members$,
  };
}

function createReviewRows(
  registry: MailDraftCardSignalsRegistry,
  reviewReader$: Computed<MailReviewReader | null>,
) {
  const memberDrafts$ = state<readonly MailDraftSignals[]>([]);
  const registerMembers$ = command(
    ({ get, set }, batch: StoredMailDraftBatch) => {
      if (get(memberDrafts$).length > 0) {
        return;
      }
      const drafts = batch.drafts.map(({ mailDraftId }) => {
        const draftHref = `/mail/drafts/${mailDraftId}`;
        return set(registry.register$, {
          mailDraftId,
          href: draftHref,
          originalUrl: new URL(draftHref, window.location.origin).href,
        });
      });
      set(memberDrafts$, drafts);
    },
  );

  // One slot per row, so a streamed chunk never copies or invalidates
  // every draft that arrived earlier.
  const entries$ = computed((get) => {
    const snapshots = new Map<string, Command<void, [MailReviewDraft]>>();
    const rows = new Map<string, Computed<Promise<MailDraftBatchRow | null>>>();
    const failures = new Map<string, Computed<MailDraftBatchRow>>();
    for (const draft of get(memberDrafts$)) {
      const { row$, snapshot$, failedRow$ } = createMailDraftBatchRow(
        draft,
        reviewReader$,
      );
      failures.set(draft.mailDraftId, failedRow$);
      snapshots.set(draft.mailDraftId, snapshot$);
      rows.set(draft.mailDraftId, row$);
    }
    return { snapshots, rows, failures };
  });
  const rememberRows$ = command(
    (
      { get, set },
      rows: readonly { mailDraftId: string; draft: MailReviewDraft | null }[],
    ) => {
      const { snapshots } = get(entries$);
      let completed = 0;
      for (const row of rows) {
        const snapshot$ = snapshots.get(row.mailDraftId);
        if (snapshot$ && row.draft) {
          set(snapshot$, row.draft);
          if (row.draft.status === "sent" || row.draft.status === "deleted") {
            completed++;
          }
        }
      }
      return completed;
    },
  );
  const rowById$ = computed((get) => {
    return get(entries$).rows;
  });
  const rows$ = computed(async (get): Promise<readonly MailDraftBatchRow[]> => {
    const map = get(rowById$);
    if (map.size === 0) {
      return [];
    }
    // Wait for the entire selection, including off-screen rows. One missing
    // receipt must not prevent review of other, independently verified mail.
    const failures = get(entries$).failures;
    const ids = [...map.keys()];
    const rows = await Promise.allSettled(
      Array.from(map.values(), (row$) => {
        return get(row$);
      }),
    );
    return rows.flatMap((row, index) => {
      if (row.status === "rejected") {
        throwIfAbort(row.reason);
        return [get(failures.get(ids[index]!)!)];
      }
      return row.value ? [row.value] : [];
    });
  });

  return {
    memberDrafts$: computed((get) => {
      return get(memberDrafts$);
    }),
    registerMembers$,
    rowById$,
    rows$,
    rememberRows$,
  };
}

function createBatchReviewSignals(
  batchId: string,
  registry: MailDraftCardSignalsRegistry,
  summary: ReturnType<typeof createBatchSummarySignals>,
  checkpoint: ReturnType<typeof gmailBatchSelection>,
) {
  const { members$ } = summary;
  const resetReviewSignal$ = resetSignal();
  const streaming$ = state(false);
  const reviewReaderState$ = state<MailReviewReader | null>(null);
  const reviewReader$ = computed((get) => {
    return get(reviewReaderState$);
  });
  const reviewStatusesState$ = state<
    ReadonlyMap<string, MailDraftStatus | null>
  >(new Map());
  const { memberDrafts$, registerMembers$, rowById$, rows$, rememberRows$ } =
    createReviewRows(registry, reviewReader$);
  const consumeReviewStream$ = command(
    async ({ get, set }, reader: MailReviewReader, signal: AbortSignal) => {
      using _stream = {
        [Symbol.dispose]() {
          if (get(reviewReader$) === reader) {
            set(streaming$, false);
          }
        },
      };
      let completed = 0;
      for await (const items of reader.items) {
        signal.throwIfAborted();
        if (get(reviewReader$) !== reader) {
          return;
        }
        completed += set(rememberRows$, items);
        const stored = get(get(members$));
        set(reviewStatusesState$, (current) => {
          let next: Map<string, MailDraftStatus | null> | null = null;
          for (const item of items) {
            const status = item.draft?.status ?? null;
            const previous = current.has(item.mailDraftId)
              ? current.get(item.mailDraftId)
              : stored?.get(item.mailDraftId.toLowerCase());
            if (status === previous) {
              continue;
            }
            next ??= new Map(current);
            next.set(item.mailDraftId, status);
          }
          return next ?? current;
        });
      }
      if (
        get(reviewReader$) === reader &&
        completed === get(memberDrafts$).length
      ) {
        await set(checkpoint.update$, { type: "complete" }, signal);
      }
    },
  );

  const startReview$ = command(({ get, set }, ownerSignal: AbortSignal) => {
    const drafts = get(memberDrafts$);
    if (ownerSignal.aborted || drafts.length === 0) {
      return;
    }
    const reviewSignal = set(resetReviewSignal$, ownerSignal);
    const versions = new Map(
      drafts.map((draft) => {
        return [draft.mailDraftId, get(draft.reloadVersion$)] as const;
      }),
    );
    const reader = createMailReviewReader(
      get(apiClient$),
      batchId,
      drafts.map((draft) => {
        return draft.mailDraftId;
      }),
      versions,
      reviewSignal,
    );
    if (get(reviewStatusesState$).size > 0) {
      set(reviewStatusesState$, new Map());
    }
    set(streaming$, true);
    set(reviewReaderState$, reader);
    detach(
      set(consumeReviewStream$, reader, reviewSignal),
      Reason.Daemon,
      "Read mail batch review stream",
    );
  });

  const refresh$ = command(({ set }, ownerSignal: AbortSignal) => {
    set(startReview$, ownerSignal);
    set(summary.card.reloadBatch$);
  });

  const preparePanel$ = command(async ({ get, set }, signal: AbortSignal) => {
    const owner = get(members$);
    const batch = await set(summary.readBatch$, signal);
    signal.throwIfAborted();
    if (!batch) {
      return null;
    }
    if (get(memberDrafts$).length === 0) {
      await set(checkpoint.update$, { type: "open", batch }, signal);
      signal.throwIfAborted();
    }
    if (get(members$) !== owner) {
      return null;
    }
    set(registerMembers$, batch);
    set(registry.subscribe$, signal);
    set(startReview$, signal);
    return batch;
  });

  return {
    memberDrafts$,
    reviewStatuses$: computed((get) => {
      return get(reviewStatusesState$);
    }),
    streaming$: computed((get) => {
      return get(streaming$);
    }),
    rowById$,
    rows$,
    rememberRows$,
    preparePanel$,
    refresh$,
  };
}

function createBatchSelectionSignals(
  checkpoint: ReturnType<typeof gmailBatchSelection>,
  {
    rows$,
    streaming$,
  }: Pick<ReturnType<typeof createBatchReviewSignals>, "rows$" | "streaming$">,
  filter$: Computed<ThreadMailFilter>,
  pending$: State<MailConfirmation<MailDraftBatchRow> | null>,
  result$: State<MailResult | null>,
) {
  const policy$ = state<BatchSelectionPolicy>({
    mode: "initial",
    overrides: new Map(),
  });

  const initialSelection$ = computed(
    async (get): Promise<ReadonlySet<string>> => {
      const restored = get(checkpoint.restored$);
      const rows = await get(rows$);
      return new Set(
        rows
          .filter((row) => {
            return row.ready && (!restored || restored.has(row.mailDraftId));
          })
          .map((row) => {
            return row.mailDraftId;
          }),
      );
    },
  );

  const selectedDrafts$ = computed(
    async (get): Promise<readonly MailDraftBatchRow[]> => {
      const policy = get(policy$);
      const rows = await get(rows$);
      const initial =
        policy.mode === "initial" ? await get(initialSelection$) : undefined;
      return rows.filter((row) => {
        return isBatchRowSelected(row.mailDraftId, row.ready, policy, initial);
      });
    },
  );

  const rememberSelection$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      const policy = get(policy$);
      const empty = policy.mode === "none" && policy.selected.size === 0;
      // A visible row can be unchecked before the other rows resolve.
      // Require a fresh choice on reload until the full selection is known.
      if (empty || get(streaming$)) {
        await set(checkpoint.update$, { type: "select", mails: [] }, signal);
        if (empty) {
          return;
        }
      }
      const selected = await get(selectedDrafts$);
      signal.throwIfAborted();
      if (get(policy$) === policy) {
        await set(
          checkpoint.update$,
          { type: "select", mails: selected },
          signal,
        );
      }
    },
  );

  const select$ = command(
    async ({ get, set }, id: string, checked: boolean, signal: AbortSignal) => {
      if (get(pending$) !== null) {
        return;
      }
      set(policy$, updateSelection(get(policy$), [id], checked));
      set(result$, null);
      await set(rememberSelection$, signal);
    },
  );

  const selectAll$ = command(
    async ({ get, set }, checked: boolean, signal: AbortSignal) => {
      if (get(pending$) !== null || get(filter$) === "sent") {
        return;
      }
      const next: BatchSelectionPolicy = checked
        ? { mode: "all", deselected: new Set<string>() }
        : { mode: "none", selected: new Set<string>() };
      set(policy$, next);
      set(result$, null);
      await set(rememberSelection$, signal);
    },
  );

  const deselectIds$ = command(({ get, set }, ids: readonly string[]) => {
    if (ids.length === 0) {
      return;
    }
    set(policy$, updateSelection(get(policy$), ids, false));
  });

  const readSelectedIds$ = command(
    async ({ get }, signal: AbortSignal): Promise<readonly string[]> => {
      const selected = await get(selectedDrafts$);
      signal.throwIfAborted();
      return selected.map((row) => {
        return row.mailDraftId;
      });
    },
  );

  return {
    selectionPolicy$: computed((get) => {
      return get(policy$);
    }),
    initialSelection$,
    selectedDrafts$,
    select$,
    selectAll$,
    adapter: {
      mails$: rows$,
      readSelectedIds$,
      deselectIds$,
    } satisfies MailBulkSelectionAdapter<MailDraftBatchRow>,
  };
}

function createBatchExpansion(
  review: Pick<
    ReturnType<typeof createBatchReviewSignals>,
    "preparePanel$" | "memberDrafts$"
  >,
) {
  const expanded$ = state<ReadonlySet<string>>(new Set());
  // A restored batch keeps the expansion choices, but each selection owns
  // its own previews. A single detail reached from this batch owns only itself.
  const panel$ = state<{
    readonly drafts: ReadonlyMap<string, MailDraftSignals>;
    readonly signal: AbortSignal;
  } | null>(null);
  const preparePanel$ = command(
    async ({ get, set }, showBatch: boolean, signal: AbortSignal) => {
      const batch = await set(review.preparePanel$, signal);
      signal.throwIfAborted();
      if (batch && showBatch) {
        const drafts = new Map(
          get(review.memberDrafts$).map((draft) => {
            return [draft.mailDraftId, draft] as const;
          }),
        );
        set(panel$, { drafts, signal });
        signal.addEventListener(
          "abort",
          () => {
            set(panel$, null);
          },
          { once: true },
        );
        for (const id of get(expanded$)) {
          const draft = drafts.get(id);
          if (draft) {
            set(draft.syncDetails$, signal);
          }
        }
      }
      return batch;
    },
  );
  const expand$ = command(
    ({ get, set }, ids: readonly string[], expanded: boolean) => {
      const panel = get(panel$);
      if (!panel) {
        return;
      }
      const next = new Set(get(expanded$));
      for (const id of ids) {
        const draft = panel.drafts.get(id);
        if (!draft || next.has(id) === expanded) {
          continue;
        }
        set(draft.syncDetails$, expanded ? panel.signal : null);
        if (expanded) {
          next.add(id);
        } else {
          next.delete(id);
        }
      }
      set(expanded$, next);
    },
  );

  return {
    preparePanel$,
    expanded$: computed((get) => {
      return get(expanded$);
    }),
    expand$,
  };
}

export function createMailDraftBatchSignals(
  batchId: string,
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
  summaryReads$ = registry.reads$,
): MailDraftBatchSignals {
  const url = mailDraftBatchRefUrl(window.location.origin, batchId);
  const originalUrl = url.href;
  const href = `${url.pathname}${url.search}`;
  const checkpoint = gmailBatchSelection(batchId);

  const summary = createBatchSummarySignals(batchId, summaryReads$);
  const { rememberRows$, ...review } = createBatchReviewSignals(
    batchId,
    registry,
    summary,
    checkpoint,
  );

  const filter$ = state<ThreadMailFilter>("all");
  const filterRead$ = computed((get) => {
    return get(filter$);
  });
  const visibleLimit$ = state(MAIL_DRAFT_BATCH_PAGE_SIZE);
  const pending$ = state<MailConfirmation<MailDraftBatchRow> | null>(null);
  const result$ = state<MailResult | null>(null);

  const selection = createBatchSelectionSignals(
    checkpoint,
    review,
    filterRead$,
    pending$,
    result$,
  );

  const bulk = createMailBulkSignals(
    registry,
    selection.adapter,
    review.refresh$,
    pending$,
    {
      result$,
      remember$: checkpoint.update$,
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
    batchId,
    originalUrl,
    href,
    threadId,
    ...summary.card,
    ...review,
    ...createBatchExpansion(review),
    selectionPolicy$: selection.selectionPolicy$,
    initialSelection$: selection.initialSelection$,
    selectedDrafts$: selection.selectedDrafts$,
    select$: selection.select$,
    selectAll$: selection.selectAll$,
    visibleLimit$: computed((get) => {
      return get(visibleLimit$);
    }),
    scrollEndRef$: createBatchScrollEndRef(visibleLimit$, review.memberDrafts$),
    rowsRefs: {
      all: createBatchRowsRef(),
      draft: createBatchRowsRef(),
      sent: createBatchRowsRef(),
    },
    filter$: filterRead$,
    setFilter$: command(({ set }, filter: ThreadMailFilter) => {
      set(filter$, filter);
    }),
    ...bulk,
    confirm$: command(
      async (
        { get, set },
        viewSignal: AbortSignal,
        rootSignal: AbortSignal,
      ) => {
        viewSignal.throwIfAborted();
        const pending = get(pending$);
        // Individual reads after an edit may be newer than the review stream.
        if (pending?.action === "delete") {
          set(rememberRows$, pending.mails);
        }
        await set(bulk.confirm$, viewSignal, rootSignal);
      },
    ),
    prepareRow$,
    result$: computed((get) => {
      return get(result$);
    }),
  };
}

export function createMailDraftBatchCardSignalsRegistry(
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchCardSignalsRegistry {
  const onDraftNotice$ = command(({ get, set }, notice: unknown): boolean => {
    const mailDraftId = parseMailDraftChangedId(notice);
    if (mailDraftId) {
      for (const batch of get(batches.values$)) {
        set(batch.reloadIfMember$, mailDraftId);
      }
    }
    return false;
  });

  const onConnectorNotice$ = command(
    ({ get, set }, payload: unknown): boolean => {
      if (isMailConnectorChange(payload)) {
        for (const batch of get(batches.values$)) {
          set(batch.reloadBatch$);
        }
      }
      return false;
    },
  );

  const subscribeBatches$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyPayloadLoop$,
      {
        scope: "credential",
        topic: null,
        includeMessage: true,
        loopCommand$: onDraftNotice$,
      },
      signal,
    );
    set(
      setAblyPayloadLoop$,
      {
        scope: "member",
        topic: "connector:changed",
        loopCommand$: onConnectorNotice$,
      },
      signal,
    );
  });

  const batches = createCardSignalsRegistry(
    (batchId: string) => {
      return batchId.toLowerCase();
    },
    (batchId) => {
      return createMailDraftBatchSignals(
        batchId.toLowerCase(),
        threadId,
        registry,
      );
    },
    subscribeBatches$,
  );

  const subscribe$ = command(({ set }, signal: AbortSignal) => {
    set(registry.subscribe$, signal);
    set(batches.subscribe$, signal);
  });

  return {
    values$: batches.values$,
    register$: batches.register$,
    subscribe$,
  };
}
