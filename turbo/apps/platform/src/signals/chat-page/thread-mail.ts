import type { GmailReview } from "./gmail-reviewed-send.ts";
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
  MailDraftStatus,
  ThreadMailSummary,
} from "@okouai/api-contracts/contracts/mail";

import { accept } from "../../lib/accept.ts";
import { ApiError } from "../../lib/api-error.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { onRef, resetSignal } from "../utils.ts";
import { hash$, replaceSearchParams$, searchParams$ } from "../route.ts";
import type {
  MailDraftCardSignalsRegistry,
  MailDraftSignals,
} from "./mail-draft.ts";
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
  readonly provider?: string | null;
  readonly draft?: { readonly provider: string } | null;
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
  readonly queued: number;
  readonly failed: number;
  readonly awaitingConfirmation: number;
  readonly skipped: number;
  readonly notStarted: number;
}
export interface MailConfirmation<Row extends MailSelectionItem> {
  readonly action: ThreadMailAction;
  readonly mails: readonly Row[];
  readonly confirmed: boolean;
  readonly approval$?: Computed<GmailReview | null>;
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

type ReadyMails = readonly Pick<MailSelectionItem, "mailDraftId">[];

export function createMailSelectionSignals<Row extends MailSelectionItem>(
  mails$: MailSource<Row>,
  filteredDrafts$: Computed<ReadyMails | Promise<ReadyMails>>,
  pending$: State<MailConfirmation<Row> | null>,
  result$: State<MailResult | null>,
  initialSelection: ReadonlySet<string> = new Set(),
) {
  const selected$ = state(initialSelection);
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
    selected$,
    selectedMails$,
    selectedDrafts$,
    select$,
    selectAll$,
  };
}

function isBatchStopAuthError(error: unknown): boolean {
  return (
    error instanceof ApiError && (error.status === 401 || error.status === 403)
  );
}

interface MutableMailCounters {
  succeeded: number;
  queued: number;
  failed: number;
  awaitingConfirmation: number;
  skipped: number;
  notStarted: number;
}

function recordBulkOutcome(
  counters: MutableMailCounters,
  outcome: { readonly outcome: string; readonly error?: unknown },
): {
  readonly stopDispatch: boolean;
  readonly stoppedByRateLimit: boolean;
  readonly keepSelected: boolean;
} {
  if (outcome.outcome === "sent" || outcome.outcome === "deleted") {
    counters.succeeded += 1;
    return {
      stopDispatch: false,
      stoppedByRateLimit: false,
      keepSelected: false,
    };
  }
  if (outcome.outcome === "queued") {
    counters.queued += 1;
    return {
      stopDispatch: false,
      stoppedByRateLimit: false,
      keepSelected: false,
    };
  }
  if (outcome.outcome === "unknown") {
    counters.awaitingConfirmation += 1;
    return {
      stopDispatch: false,
      stoppedByRateLimit: false,
      keepSelected: false,
    };
  }
  if (outcome.outcome === "rate_limited") {
    counters.notStarted += 1;
    return { stopDispatch: true, stoppedByRateLimit: true, keepSelected: true };
  }
  if (outcome.outcome === "not_started") {
    counters.notStarted += 1;
    return {
      stopDispatch: false,
      stoppedByRateLimit: false,
      keepSelected: true,
    };
  }
  if (outcome.outcome === "failed") {
    counters.failed += 1;
    return {
      stopDispatch: isBatchStopAuthError(outcome.error),
      stoppedByRateLimit: false,
      keepSelected: true,
    };
  }
  counters.skipped += 1;
  return {
    stopDispatch: false,
    stoppedByRateLimit: false,
    keepSelected: false,
  };
}

function isConfirmedBatchRejection(error: unknown): error is ApiError {
  return (
    error instanceof ApiError &&
    (error.status === 400 ||
      error.status === 401 ||
      error.status === 403 ||
      error.status === 409)
  );
}

function createServerBatchSendCommand<Row extends MailSelectionItem>({
  selection,
  refresh$,
  pending$,
  result$,
}: {
  readonly selection: ReturnType<typeof createMailSelectionSignals<Row>>;
  readonly refresh$: Command<void, []>;
  readonly pending$: State<MailConfirmation<Row> | null>;
  readonly result$: State<MailResult | null>;
}) {
  return command(
    async (
      { get, set },
      args: {
        readonly confirmed: MailConfirmation<Row>;
        readonly drafts: readonly MailDraftSignals[];
        readonly counters: MutableMailCounters;
        readonly retire: () => void;
      },
      signal: AbortSignal,
    ) => {
      const { confirmed, drafts, counters, retire } = args;
      const activeDrafts = drafts.filter((draft) => {
        if (set(draft.beginBatchSend$)) {
          return true;
        }
        counters.skipped += 1;
        return false;
      });
      if (activeDrafts.length === 0) {
        signal.removeEventListener("abort", retire);
        if (get(pending$) === confirmed) {
          set(result$, { ...counters });
          set(pending$, null);
        }
        return;
      }
      const markInterrupted = () => {
        for (const draft of activeDrafts) {
          set(draft.markBatchSendInterrupted$);
        }
      };
      signal.addEventListener("abort", markInterrupted, { once: true });
      const client = get(apiClient$)(mailContract);
      const [write] = await Promise.allSettled([
        accept(
          client.sendDrafts({
            body: {
              mailDraftIds: activeDrafts.map((draft) => {
                return draft.mailDraftId;
              }),
            },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        ),
      ]);
      signal.throwIfAborted();
      signal.removeEventListener("abort", markInterrupted);
      signal.removeEventListener("abort", retire);
      if (write.status === "rejected") {
        const error: unknown = write.reason;
        const confirmedRejected = isConfirmedBatchRejection(error);
        for (const draft of activeDrafts) {
          if (confirmedRejected) {
            set(draft.applyBatchSendItem$, {
              mailDraftId: draft.mailDraftId,
              outcome: "failed",
              message: error.message,
            });
            counters.failed += 1;
          } else {
            set(draft.markBatchSendInterrupted$);
            counters.awaitingConfirmation += 1;
          }
        }
        if (get(pending$) === confirmed) {
          set(result$, { ...counters });
          set(pending$, null);
        }
        return;
      }
      const byId = new Map(
        write.value.body.results.map((item) => {
          return [item.mailDraftId.toLowerCase(), item] as const;
        }),
      );
      let stoppedByRateLimit = false;
      const nextSelected = new Set(get(selection.selected$));
      for (const draft of activeDrafts) {
        const item = byId.get(draft.mailDraftId.toLowerCase()) ?? {
          mailDraftId: draft.mailDraftId,
          outcome: "skipped" as const,
        };
        const recorded = recordBulkOutcome(
          counters,
          set(draft.applyBatchSendItem$, item),
        );
        stoppedByRateLimit ||= recorded.stoppedByRateLimit;
        if (!recorded.keepSelected) {
          nextSelected.delete(draft.mailDraftId);
        }
      }
      if (get(pending$) === confirmed) {
        set(selection.selected$, nextSelected);
        set(result$, { ...counters });
        set(pending$, null);
        // Queued drafts refresh from the API via Ably `mailDraftChanged`.
        if (!stoppedByRateLimit && counters.queued === 0) {
          set(refresh$);
        }
      }
    },
  );
}

function createMailDispatch<Row extends MailSelectionItem>(
  pending: MailConfirmation<Row>,
) {
  const active$ = state<MailDraftSignals | null>(null);
  const confirmed = {
    ...pending,
    confirmed: true,
    approval$: computed((read) => {
      const active = read(active$);
      return active ? read(active.approval$) : null;
    }),
  };
  const counters: MutableMailCounters = {
    succeeded: 0,
    queued: 0,
    failed: 0,
    awaitingConfirmation: 0,
    skipped: 0,
    notStarted: 0,
  };
  const hasGmail =
    pending.action === "send" &&
    pending.mails.some((mail) => {
      return (mail.provider ?? mail.draft?.provider) === "gmail";
    });
  return { active$, confirmed, counters, hasGmail };
}

const registerBatchDrafts$ = command(
  (
    { set },
    registry: MailDraftCardSignalsRegistry,
    mails: ReadyMails,
    ownerSignal: AbortSignal,
  ) => {
    // A selection from the thread-wide list can include drafts with no mounted card.
    const drafts = mails.map(({ mailDraftId }) => {
      const href = `/mail/drafts/${mailDraftId}`;
      return set(registry.register$, {
        mailDraftId,
        href,
        originalUrl: new URL(href, window.location.origin).href,
      });
    });
    set(registry.subscribe$, ownerSignal);
    return drafts;
  },
);

function createMailBulkConfirmCommand<Row extends MailSelectionItem>(options: {
  readonly registry: MailDraftCardSignalsRegistry;
  readonly selection: ReturnType<typeof createMailSelectionSignals<Row>>;
  readonly refresh$: Command<void, []>;
  readonly pending$: State<MailConfirmation<Row> | null>;
  readonly result$: State<MailResult | null>;
  readonly remember$?: Command<Promise<void>, [ReadyMails, AbortSignal]>;
  readonly resetOperation$: ReturnType<typeof resetSignal>;
}) {
  const {
    registry,
    selection,
    refresh$,
    pending$,
    result$,
    resetOperation$,
    remember$,
  } = options;
  const runServerBatchSend$ = createServerBatchSendCommand(options);
  return command(async ({ get, set }, ownerSignal: AbortSignal) => {
    const pending = get(pending$);
    if (!pending || pending.confirmed) {
      return;
    }
    const signal = set(resetOperation$, ownerSignal);
    signal.throwIfAborted();
    const { active$, confirmed, counters, hasGmail } =
      createMailDispatch(pending);
    set(pending$, confirmed);
    const retire = () => {
      if (get(pending$) === confirmed) {
        set(pending$, null);
      }
    };
    signal.addEventListener("abort", retire, { once: true });
    const drafts = set(
      registerBatchDrafts$,
      registry,
      pending.mails,
      ownerSignal,
    );
    const review =
      hasGmail &&
      (await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation];
    signal.throwIfAborted();
    if (pending.action === "send" && !review) {
      await set(
        runServerBatchSend$,
        { confirmed, drafts, counters, retire },
        signal,
      );
      return;
    }
    const publishResult = () => {
      if (get(pending$) === confirmed && !signal.aborted) {
        set(result$, { ...counters });
      }
    };
    let nextIndex = 0;
    let stopDispatch = false;
    let stoppedByRateLimit = false;
    const canDispatch = () => {
      return !stopDispatch && !signal.aborted && get(pending$) === confirmed;
    };
    const worker = async () => {
      while (canDispatch() && nextIndex < drafts.length) {
        if (review && remember$) {
          await set(remember$, drafts.slice(nextIndex), signal);
          signal.throwIfAborted();
          if (!canDispatch()) {
            return;
          }
        }
        const draft = drafts[nextIndex++]!;
        set(active$, draft);
        const [step] = await Promise.allSettled([
          set(
            draft.mutate$,
            { action: pending.action, canProceed: canDispatch },
            signal,
          ),
        ]);
        if (step.status === "rejected") {
          stopDispatch = true;
          throw step.reason;
        }
        signal.throwIfAborted();
        if (get(pending$) !== confirmed) {
          return;
        }
        const recorded = recordBulkOutcome(counters, step.value);
        stopDispatch ||= recorded.stopDispatch;
        stoppedByRateLimit ||= recorded.stoppedByRateLimit;
        if (!recorded.keepSelected) {
          const next = new Set(get(selection.selected$));
          next.delete(draft.mailDraftId);
          set(selection.selected$, next);
        }
        publishResult();
      }
    };
    const settled = await Promise.allSettled([worker()]);
    signal.removeEventListener("abort", retire);
    if (signal.aborted) {
      signal.throwIfAborted();
    }
    const unexpected = settled.find((item) => {
      return item.status === "rejected";
    });
    if (unexpected && unexpected.status === "rejected") {
      if (get(pending$) === confirmed) {
        set(pending$, null);
      }
      throw unexpected.reason;
    }
    if (get(pending$) === confirmed) {
      if (nextIndex < drafts.length) {
        counters.notStarted += drafts.length - nextIndex;
        publishResult();
      }
      set(pending$, null);
      // Do not trigger an immediate full-batch GET reload storm right after a 429.
      if (!stoppedByRateLimit) {
        set(refresh$);
      }
    }
  });
}

export function createMailBulkSignals<Row extends MailSelectionItem>(
  registry: MailDraftCardSignalsRegistry,
  selection: ReturnType<typeof createMailSelectionSignals<Row>>,
  refresh$: Command<void, []>,
  pending$: State<MailConfirmation<Row> | null>,
  {
    result$,
    remember$,
  }: {
    result$: State<MailResult | null>;
    remember$?: Command<Promise<void>, [ReadyMails, AbortSignal]>;
  },
) {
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
  const confirm$ = createMailBulkConfirmCommand({
    remember$,
    registry,
    selection,
    refresh$,
    pending$,
    result$,
    resetOperation$,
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
      if (location.fromBatchId !== undefined) {
        const features = await get(featureSwitches$);
        signal.throwIfAborted();
        if (!features[FeatureSwitchKey.MailBatchSend]) {
          return;
        }
      }
      set(prepareDraft$, location.mailDraftId, signal);
    },
  );
  const filteredDrafts$ = computed(async (get) => {
    return (await get(filtered$)).filter(isReadyMail);
  });
  const selection = createMailSelectionSignals(
    mails$,
    filteredDrafts$,
    pending$,
    result$,
  );
  const bulk = createMailBulkSignals(registry, selection, refresh$, pending$, {
    result$,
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
    filteredDrafts$,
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
