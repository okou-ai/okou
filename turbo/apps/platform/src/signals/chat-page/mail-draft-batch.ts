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
  MailProvider,
  StoredMailDraftBatch,
} from "@okouai/api-contracts/contracts/mail";
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mailDraftBatchRefUrl } from "@okouai/core/mail-draft-batch";

import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import { detach, onRef, Reason, resetSignal } from "../utils.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";

import {
  createMailReviewReader,
  type MailReviewReader,
} from "./mail-draft-review.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import {
  isMailDraftReady,
  type MailDraftCardSignalsRegistry,
  type MailDraftSignals,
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

function memberStatus(
  stored: MemberStatus | undefined,
  local: MailReviewDraft | null | undefined,
): MemberStatus {
  if (local) {
    return {
      provider: local.provider,
      status: local.status,
      bounced: stored?.bounced || Boolean(local.bounces?.length),
    };
  }
  return {
    provider: stored?.provider ?? null,
    status: local === null ? "deleted" : (stored?.status ?? null),
    bounced: stored?.bounced,
  };
}

// Only presentation data survives the pane. Actions and member reads belong
// to the next pane's freshly authorized batch.
const MAX_RECENT_BATCH_PREVIEWS = 32;
const recentBatchPreviews$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return state<readonly { id: string; preview: MailDraftBatchCardPreview }[]>(
    [],
  );
});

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

type BatchSelection = ReturnType<
  typeof createMailSelectionSignals<MailDraftBatchRow>
>;
type BatchBulk = ReturnType<typeof createMailBulkSignals<MailDraftBatchRow>>;

export interface MailDraftBatchSignals
  extends
    MailDraftBatchDescriptor,
    Pick<BatchSelection, "selectedDrafts$" | "select$" | "selectAll$">,
    BatchBulk {
  readonly threadId: string | undefined;
  readonly drafts: readonly MailDraftSignals[];
  /** Display data from the batch read and this tab's own writes. */
  readonly cardSummary$: Computed<Promise<MailDraftBatchCardPreview | null>>;
  readonly knownMembers$: Computed<readonly MailDraftBatchMember[]>;
  readonly rowById: ReadonlyMap<
    string,
    Computed<Promise<MailDraftBatchRow | null>>
  >;
  readonly rows$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly filteredDrafts$: Computed<readonly MailDraftSignals[]>;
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
  readonly expand$: Command<void, [readonly string[], boolean]>;
  readonly prepareRow$: Command<
    Promise<void>,
    [ThreadMailAction, string, AbortSignal]
  >;
  readonly result$: Computed<MailResult | null>;
  readonly refresh$: Command<void, []>;
  readonly initializeSelection$: Command<Promise<void>, [AbortSignal]>;
}

export interface MailDraftBatchLinkSignals {
  readonly batchId: string;
  readonly batch$: Computed<Promise<MailDraftBatchSignals | null> | undefined>;
  readonly cachedPreview$: Computed<MailDraftBatchCardPreview | undefined>;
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

interface BatchReadOwner {
  readonly read: ReadStoredBatch;
  readonly review: (
    client: ApiClientFactory,
    ids: readonly string[],
    versions: ReadonlyMap<string, number>,
  ) => MailReviewReader;
}

function createBatchReview(
  batchId: string,
  signal: AbortSignal,
): BatchReadOwner["review"] {
  return (client, ids, versions) => {
    return createMailReviewReader(client, batchId, ids, versions, signal);
  };
}

interface BatchRegistration extends MailDraftBatchDescriptor {
  readonly drafts: readonly MailDraftSignals[];
  readonly readOwner$: State<BatchReadOwner | null>;
  readonly storedBatch$: State<StoredMailDraftBatch | null | undefined>;
}

function createMailDraftBatchRow(
  signals: MailDraftSignals,
  reader$: Computed<MailReviewReader>,
) {
  const review$ = signals.createReview(reader$);
  let snapshot: MailReviewDraft | null = null;
  return computed(async (get): Promise<MailDraftBatchRow | null> => {
    if (!(await get(featureSwitches$))[FeatureSwitchKey.MailBatchSend]) {
      return null;
    }
    const attempt = get(signals.attempt$);
    const [draftResult] = await Promise.allSettled([get(review$)]);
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
      ready: attempt === "idle" && isMailDraftReady(draft),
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
    const owner = get(descriptor.readOwner$);
    const refreshedRows = get(refreshedRows$);
    if (!owner) {
      throw new Error("Mail batch read owner is not initialized");
    }
    const client = get(apiClient$);
    // Provider reads can change the stored status before the card refreshes.
    await refreshedRows;
    await owner.read(client);
  });
  const members = descriptor.drafts.map((signals, index) => {
    return computed((get): MailDraftBatchMember => {
      const member = get(descriptor.storedBatch$)?.drafts[index];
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
      return null;
    }
    await get(refreshMembers$);
    // The batch snapshot follows detail reads. Only confirmed local writes
    // take precedence over the refreshed server statuses on the card.
    const batch = get(descriptor.storedBatch$);
    if (!batch) {
      return null;
    }
    const statuses = descriptor.drafts.map((signals, index) => {
      return memberStatus(batch.drafts[index], get(signals.writtenDraft$));
    });
    return mailDraftBatchCardPreview(batch.title, statuses);
  });
  return { knownMembers$, cardSummary$ };
}

function createMailDraftBatchExpansion(
  rowById: MailDraftBatchSignals["rowById"],
) {
  const expanded$ = state<ReadonlySet<string>>(new Set());
  const expand$ = command(
    ({ get, set }, ids: readonly string[], expanded: boolean) => {
      const next = new Set(get(expanded$));
      for (const id of ids) {
        if (!rowById.has(id)) {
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
    expanded$: computed((get) => {
      return get(expanded$);
    }),
    expand$,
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

function createMailDraftBatchList({
  mailDraftIds,
  drafts,
  readOwner$,
}: BatchRegistration) {
  const versions$ = state<ReadonlyMap<string, number>>(new Map());
  const reader$ = computed((get) => {
    const owner = get(readOwner$);
    if (!owner) {
      throw new Error("Mail batch read owner is not initialized");
    }
    return owner.review(get(apiClient$), mailDraftIds, get(versions$));
  });
  const filter$ = state<ThreadMailFilter>("all");
  const visibleLimit$ = state(MAIL_DRAFT_BATCH_PAGE_SIZE);
  const rowById = new Map(
    drafts.map((signals) => {
      return [
        signals.mailDraftId,
        createMailDraftBatchRow(signals, reader$),
      ] as const;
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
  // The toolbar can select each verified draft as it arrives. Stored statuses
  // alone cannot establish whether its recipients and access permit sending.
  const filteredDrafts$ = computed((get) => {
    if (get(filter$) === "sent") {
      return [];
    }
    return drafts.filter((draft) => {
      return get(draft.knownSummary$)?.ready && get(draft.attempt$) === "idle";
    });
  });
  return {
    rowById,
    rows$,
    resetReview$: command(({ get, set }) => {
      const versions = new Map<string, number>();
      for (const draft of drafts) {
        set(draft.reloadDraft$);
        versions.set(draft.mailDraftId, get(draft.reloadVersion$));
      }
      set(versions$, versions);
    }),
    filteredDrafts$,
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

function createBatchSelectAll(
  drafts: readonly MailDraftSignals[],
  list: ReturnType<typeof createMailDraftBatchList>,
  selection: BatchSelection,
  pending$: State<MailConfirmation<MailDraftBatchRow> | null>,
) {
  const resetSelectAll$ = resetSignal();
  return command(
    async ({ get, set }, checked: boolean, ownerSignal: AbortSignal) => {
      if (get(pending$) !== null || get(list.filter$) === "sent") {
        return;
      }
      const signal = set(resetSelectAll$, ownerSignal);
      const current = set(selection.selectAll$, checked, signal);
      if (!checked) {
        return current;
      }
      // Follow only outstanding reads from this click. Each row is added once,
      // so later arrivals cannot undo an individual deselection.
      const remaining = drafts.filter((draft) => {
        return get(draft.knownSummary$) === undefined;
      });
      await Promise.all([
        current,
        ...remaining.map(async (draft) => {
          const row$ = list.rowById.get(draft.mailDraftId)!;
          const read = get(row$);
          const row = await read;
          signal.throwIfAborted();
          if (row?.ready && get(row$) === read) {
            set(selection.select$, row.mailDraftId, true);
          }
        }),
      ]);
    },
  );
}

function createMailDraftBatchSignals(
  descriptor: BatchRegistration,
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchSignals {
  const { drafts } = descriptor;
  const list = createMailDraftBatchList(descriptor);
  const initialSelection = new Set<string>();
  const pending$ = state<MailConfirmation<MailDraftBatchRow> | null>(null);
  const result$ = state<MailResult | null>(null);
  const refreshedRows$ = state<Promise<readonly MailDraftBatchRow[]> | null>(
    null,
  );
  const refresh$ = command(({ get, set }) => {
    set(list.resetReview$);
    set(refreshedRows$, get(list.rows$));
  });
  const selection = createMailSelectionSignals(
    list.rows$,
    list.filteredDrafts$,
    pending$,
    result$,
    initialSelection,
  );
  const checkpoint = gmailBatchSelection(descriptor.batchId);
  const bulk = createMailBulkSignals(registry, selection, refresh$, pending$, {
    result$,
    remember$: checkpoint.remember$,
  });
  const initializeSelection$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      if (get(selection.selected$) !== initialSelection) {
        return;
      }
      // An interrupted first open can retry. A later open or a manual choice
      // replaces the initial set and takes precedence over this pending read.
      const rows = await get(list.rows$);
      signal.throwIfAborted();
      const restored = await set(checkpoint.restore$, signal);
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
              return row.ready && (!restored || restored.has(row.mailDraftId));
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
    selectAll$: createBatchSelectAll(drafts, list, selection, pending$),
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
    ...createMailDraftBatchExpansion(list.rowById),
    prepareRow$,
    initializeSelection$,
    result$: computed((get) => {
      return get(result$);
    }),
    refresh$,
  };
}

function createRecentBatchPreviewSignals(
  batchId: string,
  batches$: Computed<readonly MailDraftBatchSignals[]>,
  storedBatch$: State<StoredMailDraftBatch | null | undefined>,
) {
  const cachedPreview$ = computed((get) => {
    return get(get(recentBatchPreviews$)).find((entry) => {
      return entry.id === batchId;
    })?.preview;
  });
  const rememberOnExit$ = command(({ get, set }, signal: AbortSignal) => {
    const previews$ = get(recentBatchPreviews$);
    signal.addEventListener(
      "abort",
      () => {
        const lastRead = get(storedBatch$);
        if (lastRead === undefined) {
          return;
        }
        const entries = get(previews$).filter((entry) => {
          return entry.id !== batchId;
        });
        if (lastRead) {
          const active = get(batches$).find((entry) => {
            return entry.batchId === batchId;
          });
          // Both lists follow the stored batch's immutable member order.
          const members = lastRead.drafts.map((member, index) => {
            const draft = active?.drafts[index];
            return memberStatus(member, draft && get(draft.writtenDraft$));
          });
          const preview = mailDraftBatchCardPreview(lastRead.title, members);
          entries.push({ id: batchId, preview });
        }
        set(previews$, entries.slice(-MAX_RECENT_BATCH_PREVIEWS));
      },
      { once: true },
    );
  });
  return { cachedPreview$, rememberOnExit$ };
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
      const readOwner$ = state<BatchReadOwner | null>(null);
      const storedBatch$ = state<StoredMailDraftBatch | null | undefined>(
        undefined,
      );
      const pending$ = state<Promise<MailDraftBatchSignals | null> | undefined>(
        undefined,
      );
      const { cachedPreview$, rememberOnExit$ } =
        createRecentBatchPreviewSignals(batchId, batches.values$, storedBatch$);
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
            readOwner$,
            storedBatch$,
          });
          set(registry.subscribe$, signal);
          return signals;
        },
      );
      return {
        batchId,
        cachedPreview$,
        batch$: computed((get) => {
          return get(pending$);
        }),
        subscribe$: command(({ set }, signal: AbortSignal) => {
          set(rememberOnExit$, signal);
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
            signal.throwIfAborted();
            const batch = response.status === 200 ? response.body : null;
            if (version === latestRead) {
              set(storedBatch$, batch);
            }
            return batch;
          };
          set(readOwner$, { read, review: createBatchReview(batchId, signal) });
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
        return batch ?? null;
      },
    ),
    subscribe$,
  };
}
