import { command, computed, state, type Command, type Computed } from "ccstate";
import type { MailDraft } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { featureSwitches$ } from "../external/feature-switch.ts";

import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type {
  MailDraftCardSignalsRegistry,
  MailDraftSignals,
} from "./mail-draft.ts";
import type { MailDraftBatchDescriptor } from "./mail-draft-batch-url.ts";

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
  readonly rows$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly filtered$: Computed<Promise<readonly MailDraftBatchRow[]>>;
  readonly page$: Computed<
    Promise<{
      readonly rows: readonly MailDraftBatchRow[];
      readonly index: number;
      readonly start: number;
      readonly total: number;
    }>
  >;
  readonly setPage$: Command<void, [number]>;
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

export type MailDraftBatchCardSignalsRegistry = CardSignalsRegistry<
  MailDraftBatchDescriptor,
  MailDraftBatchSignals
>;

interface BatchRegistration extends MailDraftBatchDescriptor {
  readonly drafts: readonly MailDraftSignals[];
}

function createMailDraftBatchRows(drafts: readonly MailDraftSignals[]) {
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
        return {
          mailDraftId: signals.mailDraftId,
          signals,
          draft: value,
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

function createMailDraftBatchList(drafts: readonly MailDraftSignals[]) {
  const filter$ = state<ThreadMailFilter>("all");
  const pageIndex$ = state(0);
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
  const page$ = computed(async (get) => {
    const requested = get(pageIndex$);
    // The All tab knows its membership before any provider read. Let a reviewer
    // inspect one page while off-page eligibility and status totals are loading.
    const filtered = get(filter$) === "all" ? undefined : await get(filtered$);
    const total = filtered?.length ?? drafts.length;
    const last = Math.max(0, Math.ceil(total / MAIL_DRAFT_BATCH_PAGE_SIZE) - 1);
    const index = Math.min(requested, last);
    const start = index * MAIL_DRAFT_BATCH_PAGE_SIZE;
    const rows = filtered
      ? filtered.slice(start, start + MAIL_DRAFT_BATCH_PAGE_SIZE)
      : await get(pages[index]!);
    return { rows, index, start, total: rows.length > 0 ? total : 0 };
  });
  return {
    rows$,
    filtered$,
    page$,
    setPage$: command(({ set }, index: number) => {
      set(pageIndex$, Math.max(0, index));
    }),
    filter$: computed((get) => {
      return get(filter$);
    }),
    setFilter$: command(({ set }, filter: ThreadMailFilter) => {
      set(filter$, filter);
      set(pageIndex$, 0);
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
  const refresh$ = command(({ set }) => {
    for (const signals of drafts) {
      set(signals.reloadDraft$);
    }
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
    mailDraftIds: descriptor.mailDraftIds,
    title: descriptor.title,
    originalUrl: descriptor.originalUrl,
    href: descriptor.href,
    threadId,
    drafts,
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
      return JSON.stringify([
        descriptor.mailDraftIds.map((id) => {
          return id.toLowerCase();
        }),
        descriptor.title,
      ]);
    },
    (descriptor) => {
      return createMailDraftBatchSignals(descriptor, threadId, registry);
    },
  );
  return {
    values$: batches.values$,
    register$: command(({ set }, descriptor: MailDraftBatchDescriptor) => {
      const drafts = descriptor.mailDraftIds.map((mailDraftId) => {
        const href = `/mail/drafts/${mailDraftId}`;
        return set(registry.register$, {
          mailDraftId,
          href,
          originalUrl: new URL(href, window.location.origin).href,
        });
      });
      return set(batches.register$, { ...descriptor, drafts });
    }),
    subscribe$: registry.subscribe$,
  };
}
