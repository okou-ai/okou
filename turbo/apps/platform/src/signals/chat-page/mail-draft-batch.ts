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

function createMailDraftBatchSignals(
  descriptor: BatchRegistration,
  threadId: string | undefined,
  registry: MailDraftCardSignalsRegistry,
): MailDraftBatchSignals {
  const { drafts } = descriptor;
  const filter$ = state<ThreadMailFilter>("all");
  const initializedSelection$ = state(false);
  const pending$ = state<MailConfirmation<MailDraftBatchRow> | null>(null);
  const result$ = state<MailResult | null>(null);
  const rows$ = createMailDraftBatchRows(drafts);
  const filtered$ = computed(async (get) => {
    const rows = get(rows$);
    const filter = get(filter$);
    return (await rows).filter((row) => {
      return filter === "all" || row.status === filter;
    });
  });
  const refresh$ = command(({ set }) => {
    for (const signals of drafts) {
      set(signals.reloadDraft$);
    }
  });
  const selection = createMailSelectionSignals(
    rows$,
    filtered$,
    pending$,
    result$,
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
      if (get(initializedSelection$)) {
        return;
      }
      // Claim first-open initialization synchronously. A second route/card open
      // must not overwrite a selection the person already changed while loading.
      set(initializedSelection$, true);
      const initialSelection = get(selection.selected$);
      const ready = await get(selection.filteredDrafts$);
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
          ready.map((row) => {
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
    rows$,
    filtered$,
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
    filter$: computed((get) => {
      return get(filter$);
    }),
    setFilter$: command(({ set }, filter: ThreadMailFilter) => {
      set(filter$, filter);
    }),
    ...createMailDraftBatchExpansion(descriptor.mailDraftIds, filtered$),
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
