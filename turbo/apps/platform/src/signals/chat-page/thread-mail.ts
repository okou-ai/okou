import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { mailContract } from "@okouai/api-contracts/client/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  MailBatchSendResult,
  MailDraftStatus,
  ThreadMailSummary,
} from "@okouai/api-contracts/contracts/mail";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { onRef, resetSignal } from "../utils.ts";
import { hash$, replaceSearchParams$, searchParams$ } from "../route.ts";
import type { MailDraftCardSignalsRegistry } from "./mail-draft.ts";
import {
  closeThreadMailLocation$,
  threadMailLocation$,
  threadMailRoute,
} from "./thread-mail-location.ts";

export type ThreadMailFilter = "all" | "draft" | "sent";
type SelectableThreadMailSummary = ThreadMailSummary & {
  readonly ready?: boolean;
};
export type ThreadMailAction = "send" | "delete";
export interface MailSelectionItem {
  readonly mailDraftId: string;
  readonly status: MailDraftStatus | null;
  readonly ready?: boolean;
  readonly discardable?: boolean;
}
export type MailSource<Row extends MailSelectionItem> = Computed<
  Promise<readonly Row[]>
>;
export interface MailResult {
  readonly succeeded: number;
  readonly failed: number;
  readonly awaitingConfirmation: number;
  readonly skipped: number;
}
export interface MailConfirmation<Row extends MailSelectionItem> {
  readonly action: ThreadMailAction;
  readonly mails: readonly Row[];
  readonly confirmed: boolean;
}

function isReadyMail(mail: MailSelectionItem): boolean {
  return mail.status === "draft" && mail.ready !== false;
}

function isActionableMail(
  mail: MailSelectionItem,
  action: ThreadMailAction,
): boolean {
  return action === "send"
    ? isReadyMail(mail)
    : mail.status === "draft" && mail.discardable !== false;
}

export function createMailSelectionSignals<Row extends MailSelectionItem>(
  mails$: MailSource<Row>,
  filtered$: MailSource<Row>,
  pending$: State<MailConfirmation<Row> | null>,
  result$: State<MailResult | null>,
  initialSelection: ReadonlySet<string> = new Set(),
) {
  const selected$ = state(initialSelection);
  const filteredDrafts$ = computed(async (get) => {
    return (await get(filtered$)).filter((mail) => {
      return isReadyMail(mail);
    });
  });
  const selectedMails$ = computed(async (get) => {
    const mails = get(mails$);
    const selected = get(selected$);
    return (await mails).filter((mail) => {
      return mail.status === "draft" && selected.has(mail.mailDraftId);
    });
  });
  const selectedDrafts$ = computed(async (get) => {
    return (await get(selectedMails$)).filter(isReadyMail);
  });
  const select$ = command(({ get, set }, id: string, checked: boolean) => {
    if (get(pending$) !== null) {
      return;
    }
    const next = new Set(get(selected$));
    if (checked) {
      next.add(id);
    } else {
      next.delete(id);
    }
    set(selected$, next);
    set(result$, null);
  });
  const selectAll$ = command(
    async ({ get, set }, checked: boolean, signal: AbortSignal) => {
      const mails = await get(filteredDrafts$);
      signal.throwIfAborted();
      if (get(pending$) !== null) {
        return;
      }
      const next = new Set(get(selected$));
      for (const mail of mails) {
        if (checked) {
          next.add(mail.mailDraftId);
        } else {
          next.delete(mail.mailDraftId);
        }
      }
      set(selected$, next);
      set(result$, null);
    },
  );
  return {
    mails$,
    filteredDrafts$,
    selected$,
    selectedMails$,
    selectedDrafts$,
    select$,
    selectAll$,
  };
}

function createSendThreadDrafts(
  threadId: string,
  registry: MailDraftCardSignalsRegistry,
  selected$: State<ReadonlySet<string>>,
  result$: State<MailResult | null>,
) {
  return command(
    async (
      { get, set },
      draftIds: readonly string[],
      signal: AbortSignal,
    ): Promise<boolean> => {
      const client = get(apiClient$)(mailContract);
      const [request] = await Promise.allSettled([
        accept(
          client.sendThreadDrafts({
            params: { threadId },
            body: { draftIds: [...draftIds] },
            fetchOptions: { signal },
          }),
          [200, 400, 401, 403, 404],
          signal,
          { showErrorToast: false },
        ),
      ]);
      signal.throwIfAborted();
      if (request.status === "fulfilled" && request.value.status === 404) {
        // Older API builds lack this route. A 404 from the new route also
        // occurs before any provider write is admitted.
        return false;
      }
      const results = new Map<string, MailBatchSendResult["outcome"]>();
      if (request.status === "fulfilled" && request.value.status === 200) {
        for (const item of request.value.body.results) {
          results.set(item.mailDraftId, item.outcome);
        }
      }
      const fallback =
        request.status === "rejected" || request.value.status === 200
          ? "unknown"
          : "failed";
      const nextSelection = new Set(get(selected$));
      const counts = { sent: 0, failed: 0, unknown: 0, skipped: 0 };
      for (const id of draftIds) {
        const outcome = results.get(id) ?? fallback;
        counts[outcome] += 1;
        if (outcome !== "failed") {
          nextSelection.delete(id);
        }
      }
      set(selected$, nextSelection);
      set(result$, {
        succeeded: counts.sent,
        failed: counts.failed,
        awaitingConfirmation: counts.unknown,
        skipped: counts.skipped,
      });
      // Only invalidate cards already loaded here. The list GET can refresh
      // the rest from stored summaries without reads for every selected draft.
      const submitted = new Set(draftIds);
      for (const card of get(registry.values$)) {
        if (submitted.has(card.mailDraftId)) {
          set(card.reloadDraft$);
        }
      }
      return true;
    },
  );
}

function createSerialMailOperation<Row extends MailSelectionItem>(
  registry: MailDraftCardSignalsRegistry,
  selection: ReturnType<typeof createMailSelectionSignals<Row>>,
  result$: State<MailResult | null>,
) {
  return command(
    async (
      { get, set },
      pending: MailConfirmation<Row>,
      ownerSignal: AbortSignal,
      signal: AbortSignal,
    ) => {
      // A selection from the thread-wide list can include drafts with no mounted card.
      const drafts = pending.mails.map(({ mailDraftId }) => {
        const href = `/mail/drafts/${mailDraftId}`;
        return set(registry.register$, {
          mailDraftId,
          href,
          originalUrl: new URL(href, window.location.origin).href,
        });
      });
      set(registry.subscribe$, ownerSignal);
      let succeeded = 0;
      let failed = 0;
      let awaitingConfirmation = 0;
      let skipped = 0;
      for (const draft of drafts) {
        signal.throwIfAborted();
        // Re-read the explicit source before each turn; never widen a confirmation
        // to the full thread or send a row which stopped being ready.
        const source = await get(selection.mails$);
        signal.throwIfAborted();
        const current = source.find((row) => {
          return row.mailDraftId === draft.mailDraftId;
        });
        if (!current || !isActionableMail(current, pending.action)) {
          skipped += 1;
        } else {
          const outcome = await set(draft.mutate$, pending.action, signal);
          signal.throwIfAborted();
          if (outcome.outcome === "sent" || outcome.outcome === "deleted") {
            succeeded += 1;
          } else if (outcome.outcome === "unknown") {
            awaitingConfirmation += 1;
          } else if (outcome.outcome === "failed") {
            failed += 1;
          } else {
            skipped += 1;
          }
          if (outcome.outcome !== "failed") {
            const next = new Set(get(selection.selected$));
            next.delete(draft.mailDraftId);
            set(selection.selected$, next);
          }
        }
        set(result$, { succeeded, failed, awaitingConfirmation, skipped });
      }
    },
  );
}

export function createMailBulkSignals<Row extends MailSelectionItem>(
  registry: MailDraftCardSignalsRegistry,
  selection: ReturnType<typeof createMailSelectionSignals<Row>>,
  refresh$: Command<void, []>,
  pending$: State<MailConfirmation<Row> | null>,
  options: {
    readonly result$: State<MailResult | null>;
    readonly threadId?: string;
  },
) {
  const { result$, threadId } = options;
  const sendThreadDrafts$ = threadId
    ? createSendThreadDrafts(threadId, registry, selection.selected$, result$)
    : null;
  const serial$ = createSerialMailOperation(registry, selection, result$);
  const resetOperation$ = resetSignal();
  const prepareMails$ = command(
    async (
      { get, set },
      action: ThreadMailAction,
      ids: readonly string[],
      ownerSignal: AbortSignal,
    ) => {
      if (get(pending$) !== null) {
        return;
      }
      const signal = set(resetOperation$, ownerSignal);
      const requested = new Set(ids);
      const source = await get(selection.mails$);
      signal.throwIfAborted();
      const mails = source.filter((mail) => {
        return (
          requested.has(mail.mailDraftId) && isActionableMail(mail, action)
        );
      });
      if (get(pending$) === null && mails.length > 0) {
        set(pending$, { action, mails, confirmed: false });
        set(result$, null);
      }
    },
  );
  const prepare$ = command(
    async ({ get, set }, action: ThreadMailAction, signal: AbortSignal) => {
      await set(prepareMails$, action, [...get(selection.selected$)], signal);
    },
  );
  const cancel$ = command(({ set }) => {
    // Cancellation retires the queue, not the provider write. A request already
    // in flight keeps its shared unknown/readback-required state.
    set(resetOperation$);
    set(pending$, null);
  });
  const confirm$ = command(async ({ get, set }, ownerSignal: AbortSignal) => {
    const pending = get(pending$);
    if (!pending || pending.confirmed) {
      return;
    }
    const signal = set(resetOperation$, ownerSignal);
    signal.throwIfAborted();
    const confirmed = { ...pending, confirmed: true };
    set(pending$, confirmed);
    const retire = () => {
      if (get(pending$) === confirmed) {
        set(pending$, null);
      }
    };
    signal.addEventListener("abort", retire, { once: true });
    if (
      sendThreadDrafts$ &&
      pending.action === "send" &&
      pending.mails.length > 1 &&
      pending.mails.length <= 100
    ) {
      const handled = await set(
        sendThreadDrafts$,
        pending.mails.map((mail) => {
          return mail.mailDraftId;
        }),
        signal,
      );
      signal.throwIfAborted();
      if (handled) {
        signal.removeEventListener("abort", retire);
        set(pending$, null);
        set(refresh$);
        return;
      }
    }
    await set(serial$, pending, ownerSignal, signal);
    signal.throwIfAborted();
    signal.removeEventListener("abort", retire);
    set(pending$, null);
    set(refresh$);
  });
  return {
    prepare$,
    prepareMails$,
    cancel$,
    confirm$,
    pending$: computed((get) => {
      return get(pending$);
    }),
  };
}

function createMailListRef() {
  let scrollTop = 0;
  return onRef(
    command((_context, element: HTMLDivElement, signal: AbortSignal) => {
      element.scrollTop = scrollTop;
      element.addEventListener(
        "scroll",
        () => {
          scrollTop = element.scrollTop;
        },
        { signal },
      );
    }),
  );
}

function createMailLocationSignals(threadId: string) {
  const open$ = computed((get) => {
    const location = get(threadMailLocation$);
    return location?.threadId === threadId && location.view === "list";
  });
  const query$ = computed((get) => {
    const params = get(searchParams$);
    return params.get("mailThread") === threadId
      ? (params.get("mailQuery") ?? "")
      : "";
  });
  const filter$ = computed((get): ThreadMailFilter => {
    const params = get(searchParams$);
    const filter =
      params.get("mailThread") === threadId ? params.get("mailFilter") : null;
    return filter === "draft" || filter === "sent" ? filter : "all";
  });
  const setQuery$ = command(({ get, set }, query: string) => {
    const { params, hash } = threadMailRoute(
      get(searchParams$),
      get(hash$),
      threadId,
      {
        view: "list",
      },
    );
    if (query) {
      params.set("mailQuery", query);
    } else {
      params.delete("mailQuery");
    }
    set(replaceSearchParams$, params, {}, hash);
  });
  const setFilter$ = command(({ get, set }, filter: ThreadMailFilter) => {
    const { params, hash } = threadMailRoute(
      get(searchParams$),
      get(hash$),
      threadId,
      {
        view: "list",
      },
    );
    if (filter === "all") {
      params.delete("mailFilter");
    } else {
      params.set("mailFilter", filter);
    }
    set(replaceSearchParams$, params, {}, hash);
  });
  const close$ = command(({ get, set }) => {
    // A delayed popup dismissal must not close the detail that replaced it.
    if (get(open$)) {
      set(closeThreadMailLocation$, threadId);
    }
  });
  return { open$, close$, query$, setQuery$, filter$, setFilter$ };
}

function createThreadMailSourceSignals(
  threadId: string,
  registry: MailDraftCardSignalsRegistry,
  latestRunFinish$: Computed<Promise<string | undefined>>,
  open$: Computed<boolean>,
) {
  const reloadVersion$ = state(0);
  const listedMails$ = computed(async (get) => {
    get(reloadVersion$);
    get(open$);
    // Refresh for new links and completed runs, including links outside the
    // currently rendered transcript window.
    get(registry.values$);
    const latestRunFinish = get(latestRunFinish$);
    const client = get(apiClient$)(mailContract);
    await latestRunFinish;
    const response = await accept(
      client.listThreadMail({ params: { threadId } }),
      [200],
    );
    return response.body.mails;
  });
  const mails$ = computed(
    async (get): Promise<SelectableThreadMailSummary[]> => {
      const listed = get(listedMails$);
      const reads = get(registry.values$).map((signals) => {
        return {
          id: signals.mailDraftId,
          draft: get(signals.draft$),
          ready: get(signals.ready$),
        };
      });
      const snapshots = await Promise.all(
        reads.map(async ({ id, draft, ready }) => {
          const [draftResult, readyResult] = await Promise.allSettled([
            draft,
            ready,
          ] as const);
          return { id, draftResult, readyResult };
        }),
      );
      const byId = new Map(
        snapshots.map((snapshot) => {
          return [snapshot.id, snapshot];
        }),
      );
      return (await listed).flatMap((mail): SelectableThreadMailSummary[] => {
        const snapshot = byId.get(mail.mailDraftId);
        if (!snapshot) {
          return [mail];
        }
        const draft =
          snapshot.draftResult.status === "fulfilled"
            ? snapshot.draftResult.value
            : undefined;
        if (draft === null || draft?.status === "deleted") {
          return [];
        }
        return [
          {
            ...mail,
            ...(draft
              ? {
                  status: draft.status,
                  subject: draft.subject,
                  from: draft.from,
                }
              : {}),
            ready:
              snapshot.readyResult.status === "fulfilled" &&
              snapshot.readyResult.value,
          },
        ];
      });
    },
  );
  const refresh$ = command(({ set }) => {
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });
  return { mails$, refresh$ };
}

export function createThreadMailSignals(
  threadId: string,
  registry: MailDraftCardSignalsRegistry,
  latestRunFinish$: Computed<Promise<string | undefined>>,
) {
  const location = createMailLocationSignals(threadId);
  const pending$ = state<MailConfirmation<SelectableThreadMailSummary> | null>(
    null,
  );
  const result$ = state<MailResult | null>(null);
  const { mails$, refresh$ } = createThreadMailSourceSignals(
    threadId,
    registry,
    latestRunFinish$,
    location.open$,
  );
  const filtered$ = computed(async (get) => {
    const mails = get(mails$);
    const filter = get(location.filter$);
    const query = get(location.query$).trim().toLocaleLowerCase();
    return (await mails).filter((mail) => {
      return (
        (filter === "all" || mail.status === filter) &&
        (!query ||
          `${mail.subject} ${mail.from}`.toLocaleLowerCase().includes(query))
      );
    });
  });
  const prepareDraft$ = command(
    ({ set }, mailDraftId: string, signal: AbortSignal) => {
      const href = `/mail/drafts/${mailDraftId}`;
      set(registry.register$, {
        mailDraftId,
        href,
        originalUrl: new URL(href, window.location.origin).href,
      });
      // A draft opened from the list may be outside the prepared transcript.
      set(registry.subscribe$, signal);
    },
  );
  const prepareLocation$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      const location = get(threadMailLocation$);
      if (location?.threadId !== threadId || location.view !== "detail") {
        return;
      }
      if (location.fromBatch) {
        const features = await get(featureSwitches$);
        signal.throwIfAborted();
        if (!features[FeatureSwitchKey.MailBatchSend]) {
          return;
        }
      }
      set(prepareDraft$, location.mailDraftId, signal);
    },
  );
  const selection = createMailSelectionSignals(
    mails$,
    filtered$,
    pending$,
    result$,
  );
  const bulk = createMailBulkSignals(registry, selection, refresh$, pending$, {
    result$,
    threadId,
  });
  const menuAnchor$ = state<HTMLElement | null>(null);
  return {
    ...location,
    menuAnchor$: computed((get) => {
      return get(menuAnchor$);
    }),
    menuAnchorRef$: onRef(
      command(({ set }, element: HTMLElement, signal: AbortSignal) => {
        set(menuAnchor$, element);
        signal.addEventListener(
          "abort",
          () => {
            return set(menuAnchor$, null);
          },
          {
            once: true,
          },
        );
      }),
    ),

    prepareDraft$,
    prepareLocation$,
    refresh$,
    filtered$,
    ...selection,
    selected$: computed((get) => {
      return get(selection.selected$);
    }),
    ...bulk,
    result$: computed((get) => {
      return get(result$);
    }),
    listRef$: createMailListRef(),
    backLinkRef$: onRef(
      command((_context, element: HTMLAnchorElement, _signal: AbortSignal) => {
        element.focus({ preventScroll: true });
      }),
    ),
  };
}

export type ThreadMailSignals = ReturnType<typeof createThreadMailSignals>;
