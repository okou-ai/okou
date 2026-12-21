import { gmailBatchSelection } from "./gmail-batch-selection.ts";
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
  MailDraftBatchMember,
  MailDraftStatus,
  MailProvider,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mailDraftBatchRefUrl } from "@okouai/core/mail-draft-batch";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import { detach, onRef, Reason, resetSignal } from "../utils.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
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

// Bounded session-scoped presentation cache so switching back to a chat keeps
// showing the previous batch card while `getBatch` revalidates in the background.
const MAX_RECENT_BATCH_PREVIEWS = 32;
const recentBatchPreviews$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return state<readonly { id: string; preview: MailDraftBatchCardPreview }[]>(
    [],
  );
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
  readonly readError?: unknown;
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
  readonly select$: Command<void, [string, boolean]>;
  readonly selectAll$: Command<void, [boolean]>;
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
    [AbortSignal]
  >;
  /** Reload the batch summary (`GET /api/mail/batches/:batchId`). */
  readonly reloadBatch$: Command<void, []>;
  /** Reload the batch summary only if `mailDraftId` belongs to this batch (or membership is not loaded yet). */
  readonly reloadIfMember$: Command<void, [string]>;
  /** Reload the streaming review + batch summary. */
  readonly refresh$: Command<void, [AbortSignal]>;
  /** Record the latest card preview into the bounded session cache on unmount. */
  readonly rememberPreview$: Command<void, []>;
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
  draftResult: PromiseSettledResult<MailReviewDraft | null>,
  snapshot: MailReviewDraft | null,
): MailDraftBatchRow {
  const draft = draftResult.status === "fulfilled" ? draftResult.value : null;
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
    readFailed: draftResult.status === "rejected",
    ...(draftResult.status === "rejected"
      ? { readError: draftResult.reason as unknown }
      : {}),
  };
}

function createMailDraftBatchRow(
  signals: MailDraftSignals,
  reviewReader$: Computed<MailReviewReader | null>,
) {
  let snapshot: MailReviewDraft | null = null;
  let readSeq = 0;
  return computed(async (get): Promise<MailDraftBatchRow | null> => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return null;
    }
    const outcome = get(signals.outcome$);
    const version = get(signals.reloadVersion$);
    const review = get(reviewReader$);
    if (review === null) {
      return null;
    }
    const seq = ++readSeq;
    const readPromise =
      version !== (review.versions.get(signals.mailDraftId) ?? 0)
        ? get(signals.draft$)
        : review.read(signals.mailDraftId);
    const [draftResult] = await Promise.allSettled([readPromise]);
    if (
      seq === readSeq &&
      draftResult.status === "fulfilled" &&
      draftResult.value
    ) {
      snapshot = draftResult.value;
    }
    return buildBatchRow(signals, outcome, draftResult, snapshot);
  });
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

function createBatchSummarySignals(batchId: string) {
  const batchReloadVersion$ = state(0);
  let lastPreview: MailDraftBatchCardPreview | null | undefined;
  let knownMembers: ReadonlyMap<string, MailDraftStatus | null> | null = null;
  let storedBatchSeq = 0;
  let previewSeq = 0;

  const storedBatch$ = computed(
    async (get): Promise<StoredMailDraftBatch | null> => {
      get(batchReloadVersion$);
      const seq = ++storedBatchSeq;
      const features = await get(featureSwitches$);
      if (!features[FeatureSwitchKey.MailBatchSend]) {
        return null;
      }
      const response = await accept(
        get(apiClient$)(mailContract).getBatch({
          params: { batchId },
        }),
        [200, 404],
      );
      if (response.status === 200) {
        if (seq === storedBatchSeq) {
          knownMembers = new Map(
            response.body.drafts.map((draft) => {
              return [draft.mailDraftId.toLowerCase(), draft.status] as const;
            }),
          );
        }
        return response.body;
      }
      if (seq === storedBatchSeq) {
        knownMembers = new Map();
      }
      return null;
    },
  );

  const cardSummary$ = computed(
    async (get): Promise<MailDraftBatchCardPreview | null> => {
      const seq = ++previewSeq;
      const batch = await get(storedBatch$);
      const preview = batch
        ? mailDraftBatchCardPreview(batch.title, batch.drafts)
        : null;
      if (seq === previewSeq) {
        lastPreview = preview;
      }
      return preview;
    },
  );

  const cachedPreview$ = computed((get) => {
    return get(get(recentBatchPreviews$)).find((entry) => {
      return entry.id === batchId;
    })?.preview;
  });

  const rememberPreview$ = command(({ get, set }) => {
    if (lastPreview === undefined) {
      return;
    }
    const previews$ = get(recentBatchPreviews$);
    const entries = get(previews$).filter((entry) => {
      return entry.id !== batchId;
    });
    if (lastPreview) {
      entries.push({ id: batchId, preview: lastPreview });
    }
    set(previews$, entries.slice(-MAX_RECENT_BATCH_PREVIEWS));
  });

  const reloadBatch$ = command(({ set }) => {
    set(batchReloadVersion$, (version) => {
      return version + 1;
    });
  });

  const reloadIfMember$ = command(({ set }, mailDraftId: string) => {
    if (knownMembers === null || knownMembers.has(mailDraftId.toLowerCase())) {
      set(reloadBatch$);
    }
  });

  const readStoredStatus = (
    mailDraftId: string,
  ): MailDraftStatus | null | undefined => {
    return knownMembers?.get(mailDraftId.toLowerCase());
  };

  return {
    storedBatch$,
    cardSummary$,
    cachedPreview$,
    rememberPreview$,
    reloadBatch$,
    reloadIfMember$,
    readStoredStatus,
  };
}

function buildBatchRowMap(
  drafts: readonly MailDraftSignals[],
  reviewReader$: Computed<MailReviewReader | null>,
) {
  return new Map(
    drafts.map((draft) => {
      return [
        draft.mailDraftId,
        createMailDraftBatchRow(draft, reviewReader$),
      ] as const;
    }),
  );
}

function createBatchReviewSignals(
  batchId: string,
  registry: MailDraftCardSignalsRegistry,
  storedBatch$: Computed<Promise<StoredMailDraftBatch | null>>,
  reloadBatch$: Command<void, []>,
  readStoredStatus: (mailDraftId: string) => MailDraftStatus | null | undefined,
) {
  const memberDrafts$ = state<readonly MailDraftSignals[]>([]);
  const resetReviewSignal$ = resetSignal();
  const reviewReaderState$ = state<MailReviewReader | null>(null);
  const reviewReader$ = computed((get) => {
    return get(reviewReaderState$);
  });
  const reviewStatusesState$ = state<
    ReadonlyMap<string, MailDraftStatus | null>
  >(new Map());
  const rowByIdState$ = state<
    ReadonlyMap<string, Computed<Promise<MailDraftBatchRow | null>>>
  >(new Map());
  const rowById$ = computed((get) => {
    return get(rowByIdState$);
  });

  const rows$ = computed(async (get): Promise<readonly MailDraftBatchRow[]> => {
    const map = get(rowById$);
    if (map.size === 0) {
      return [];
    }
    const rows = await Promise.all(
      Array.from(map.values(), (row$) => {
        return get(row$);
      }),
    );
    return rows.filter((row) => {
      return row !== null;
    });
  });

  const consumeReviewStream$ = command(
    async ({ set }, reader: MailReviewReader, signal: AbortSignal) => {
      for await (const items of reader.items) {
        signal.throwIfAborted();
        set(reviewStatusesState$, (current) => {
          let next: Map<string, MailDraftStatus | null> | null = null;
          for (const item of items) {
            const status = item.draft?.status ?? null;
            const previous = current.has(item.mailDraftId)
              ? current.get(item.mailDraftId)
              : readStoredStatus(item.mailDraftId);
            if (status === previous) {
              continue;
            }
            next ??= new Map(current);
            next.set(item.mailDraftId, status);
          }
          return next ?? current;
        });
      }
    },
  );

  const startReview$ = command(({ get, set }, ownerSignal: AbortSignal) => {
    const drafts = get(memberDrafts$);
    if (drafts.length === 0) {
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
    set(reviewReaderState$, reader);
    detach(
      set(consumeReviewStream$, reader, reviewSignal),
      Reason.Daemon,
      "Read mail batch review stream",
    );
  });

  const refresh$ = command(({ set }, ownerSignal: AbortSignal) => {
    set(startReview$, ownerSignal);
    set(reloadBatch$);
  });

  const preparePanel$ = command(async ({ get, set }, signal: AbortSignal) => {
    const batch = await get(storedBatch$);
    signal.throwIfAborted();
    if (!batch) {
      return null;
    }
    if (get(memberDrafts$).length === 0) {
      const drafts = batch.drafts.map(({ mailDraftId }) => {
        const draftHref = `/mail/drafts/${mailDraftId}`;
        return set(registry.register$, {
          mailDraftId,
          href: draftHref,
          originalUrl: new URL(draftHref, window.location.origin).href,
        });
      });
      set(memberDrafts$, drafts);
      set(rowByIdState$, buildBatchRowMap(drafts, reviewReader$));
    }
    set(registry.subscribe$, signal);
    set(startReview$, signal);
    return batch;
  });

  return {
    memberDrafts$: computed((get) => {
      return get(memberDrafts$);
    }),
    reviewStatuses$: computed((get) => {
      return get(reviewStatusesState$);
    }),
    rowById$,
    rows$,
    preparePanel$,
    refresh$,
  };
}

function createBatchSelectionSignals(
  batchId: string,
  rows$: Computed<Promise<readonly MailDraftBatchRow[]>>,
  filter$: Computed<ThreadMailFilter>,
  pending$: State<MailConfirmation<MailDraftBatchRow> | null>,
  result$: State<MailResult | null>,
) {
  const checkpoint = gmailBatchSelection(batchId);
  const policy$ = state<BatchSelectionPolicy>({
    mode: "initial",
    overrides: new Map(),
  });

  const initialSelection$ = computed(
    async (get): Promise<ReadonlySet<string>> => {
      const [rows, restored] = await Promise.all([
        get(rows$),
        get(checkpoint.restored$),
      ]);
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

  const select$ = command(({ get, set }, id: string, checked: boolean) => {
    if (get(pending$) !== null) {
      return;
    }
    const current = get(policy$);
    if (current.mode === "all") {
      const deselected = new Set(current.deselected);
      if (checked) {
        deselected.delete(id);
      } else {
        deselected.add(id);
      }
      set(policy$, { mode: "all", deselected });
    } else if (current.mode === "none") {
      const selected = new Set(current.selected);
      if (checked) {
        selected.add(id);
      } else {
        selected.delete(id);
      }
      set(policy$, { mode: "none", selected });
    } else {
      const overrides = new Map(current.overrides);
      overrides.set(id, checked);
      set(policy$, { mode: "initial", overrides });
    }
    set(result$, null);
  });

  const selectAll$ = command(({ get, set }, checked: boolean) => {
    if (get(pending$) !== null || get(filter$) === "sent") {
      return;
    }
    const next: BatchSelectionPolicy = checked
      ? { mode: "all", deselected: new Set<string>() }
      : { mode: "none", selected: new Set<string>() };
    set(policy$, next);
    set(result$, null);
  });

  const deselectIds$ = command(({ get, set }, ids: readonly string[]) => {
    if (ids.length === 0) {
      return;
    }
    const current = get(policy$);
    if (current.mode === "none") {
      const selected = new Set(current.selected);
      for (const id of ids) {
        selected.delete(id);
      }
      set(policy$, { mode: "none", selected });
    } else if (current.mode === "all") {
      const deselected = new Set(current.deselected);
      for (const id of ids) {
        deselected.add(id);
      }
      set(policy$, { mode: "all", deselected });
    } else {
      const overrides = new Map(current.overrides);
      for (const id of ids) {
        overrides.set(id, false);
      }
      set(policy$, { mode: "initial", overrides });
    }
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
    checkpoint,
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

export function createMailDraftBatchSignals(
  batchId: string,
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchSignals {
  const url = mailDraftBatchRefUrl(window.location.origin, batchId);
  const originalUrl = url.href;
  const href = `${url.pathname}${url.search}`;

  const { readStoredStatus, ...summary } = createBatchSummarySignals(batchId);
  const review = createBatchReviewSignals(
    batchId,
    registry,
    summary.storedBatch$,
    summary.reloadBatch$,
    readStoredStatus,
  );

  const filter$ = state<ThreadMailFilter>("all");
  const filterRead$ = computed((get) => {
    return get(filter$);
  });
  const visibleLimit$ = state(MAIL_DRAFT_BATCH_PAGE_SIZE);
  const expanded$ = state<ReadonlySet<string>>(new Set());
  const pending$ = state<MailConfirmation<MailDraftBatchRow> | null>(null);
  const result$ = state<MailResult | null>(null);

  const selection = createBatchSelectionSignals(
    batchId,
    review.rows$,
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
      remember$: selection.checkpoint.remember$,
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

  const expand$ = command(
    ({ get, set }, ids: readonly string[], expanded: boolean) => {
      const known = get(review.rowById$);
      const next = new Set(get(expanded$));
      for (const id of ids) {
        if (!known.has(id)) {
          continue;
        }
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
    batchId,
    originalUrl,
    href,
    threadId,
    ...summary,
    ...review,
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
    expanded$: computed((get) => {
      return get(expanded$);
    }),
    expand$,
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
  const byId = new Map<string, MailDraftBatchSignals>();

  const onDraftNotice$ = command(({ set }, notice: unknown): boolean => {
    const mailDraftId = parseMailDraftChangedId(notice);
    if (mailDraftId) {
      for (const batch of byId.values()) {
        set(batch.reloadIfMember$, mailDraftId);
      }
    }
    return false;
  });

  const onConnectorNotice$ = command(({ set }, payload: unknown): boolean => {
    if (isMailConnectorChange(payload)) {
      for (const batch of byId.values()) {
        set(batch.reloadBatch$);
      }
    }
    return false;
  });

  const subscribeBatches$ = command(({ set }, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        for (const batch of byId.values()) {
          set(batch.rememberPreview$);
        }
      },
      { once: true },
    );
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
      const normalized = batchId.toLowerCase();
      const signals = createMailDraftBatchSignals(
        normalized,
        threadId,
        registry,
      );
      byId.set(normalized, signals);
      return signals;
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
