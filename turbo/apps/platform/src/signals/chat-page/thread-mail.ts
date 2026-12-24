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
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  MailDraftStatus,
  ThreadMailSummary,
} from "@okouai/api-contracts/contracts/mail";

import { accept } from "../../lib/accept.ts";
import { ApiError } from "../../lib/api-error.ts";
import { rootSignal$ } from "../root-signal.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { onRef, resetSignal } from "../utils.ts";
import { replacePanelParams$, panelSearchParams$ } from "../route.ts";
import {
  gmailReviewId,
  type MailDraftCardSignalsRegistry,
  type MailDraftSignals,
} from "./mail-draft.ts";
import {
  closeThreadMailLocation$,
  threadMailLocation$,
  threadMailParams,
} from "./thread-mail-location.ts";

export type ThreadMailFilter = "all" | "draft" | "sent";
export type ThreadMailAction = "send" | "delete";

export interface MailSelectionItem {
  readonly provider?: string | null;
  readonly gmailReview?: "trashing";
  readonly gmailMessageId?: string;
  readonly draft?: Pick<
    MailReviewDraft,
    "provider" | "gmailMessageId" | "gmailReview"
  > | null;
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
}

function selectedGmailReviewId(mail: MailSelectionItem) {
  return mail.draft ? gmailReviewId(mail.draft) : mail.gmailMessageId;
}

function isReadyMail(mail: MailSelectionItem): boolean {
  return mail.status === "draft" && !mail.gmailReview && mail.ready !== false;
}

function isActionableMail(
  mail: MailSelectionItem,
  action: ThreadMailAction,
): boolean {
  return action === "send"
    ? isReadyMail(mail)
    : mail.status === "draft" &&
        !mail.gmailReview &&
        mail.discardable !== false;
}

type ReadyMails = readonly Pick<MailSelectionItem, "mailDraftId">[];

export type MailSelectionChange =
  | { readonly type: "select"; readonly mails: ReadyMails }
  | { readonly type: "deselect"; readonly mailDraftId: string };

type RememberSelection = Command<
  Promise<void>,
  [MailSelectionChange, AbortSignal]
>;

export interface MailBulkSelectionAdapter<Row extends MailSelectionItem> {
  readonly mails$: MailSource<Row>;
  readonly readSelectedIds$: Command<Promise<readonly string[]>, [AbortSignal]>;
  readonly deselectIds$: Command<void, [readonly string[]]>;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.selected$
function createThreadMailSelectionSignals(
  mails$: MailSource<ThreadMailSummary>,
  filteredDrafts$: Computed<Promise<readonly ThreadMailSummary[]>>,
  pending$: State<MailConfirmation<ThreadMailSummary> | null>,
  result$: State<MailResult | null>,
) {
  const selected$ = state<ReadonlySet<string>>(new Set());
  const selectedMails$ = computed(async (get) => {
    const mails = get(mails$);
    const selected = get(selected$);
    return (await mails).filter((mail) => {
      return isReadyMail(mail) && selected.has(mail.mailDraftId);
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
  const readSelectedIds$ = command(
    ({ get }, signal: AbortSignal): Promise<readonly string[]> => {
      signal.throwIfAborted();
      return Promise.resolve([...get(selected$)]);
    },
  );
  const deselectIds$ = command(({ get, set }, ids: readonly string[]) => {
    if (ids.length === 0) {
      return;
    }
    const next = new Set(get(selected$));
    for (const id of ids) {
      next.delete(id);
    }
    set(selected$, next);
  });
  return {
    mails$,
    selected$,
    selectedMails$,
    selectedDrafts$,
    select$,
    selectAll$,
    adapter: {
      mails$,
      readSelectedIds$,
      deselectIds$,
    } satisfies MailBulkSelectionAdapter<ThreadMailSummary>,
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
  readonly selection: MailBulkSelectionAdapter<Row>;
  readonly refresh$: Command<void, [AbortSignal]>;
  readonly pending$: State<MailConfirmation<Row> | null>;
  readonly result$: State<MailResult | null>;
}) {
  return command(
    async (
      { get, set },
      args: {
        readonly target: MailConfirmation<Row>;
        readonly drafts: readonly MailDraftSignals[];
        readonly counters: MutableMailCounters;
      },
      ownerSignal: AbortSignal,
      signal: AbortSignal,
    ): Promise<void> => {
      const { target, drafts, counters } = args;
      const activeDrafts = drafts.filter((draft) => {
        if (set(draft.beginBatchSend$)) {
          return true;
        }
        counters.skipped += 1;
        return false;
      });
      if (activeDrafts.length === 0) {
        if (get(pending$) === target) {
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
        if (get(pending$) === target) {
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
      const toDeselect: string[] = [];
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
          toDeselect.push(draft.mailDraftId);
        }
      }
      if (get(pending$) === target) {
        set(selection.deselectIds$, toDeselect);
        set(result$, { ...counters });
        set(pending$, null);
        // Queued drafts refresh from the API via Ably `mailDraftChanged`.
        // Run synchronously in the same tick as `applyBatchSendItem$` so
        // `reviewReader.versions` matches the bumped `reloadVersion$` before
        // rows re-evaluate.
        if (!stoppedByRateLimit && counters.queued === 0) {
          set(refresh$, ownerSignal);
        }
      }
    },
  );
}

const registerBatchDrafts$ = command(
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].gmailAttachments.files$
  (
    { set },
    registry: MailDraftCardSignalsRegistry,
    mails: ReadyMails,
    ownerSignal: AbortSignal,
  ) => {
    // A selection from the thread-wide list can include drafts with no mounted card.
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.gmailAttachments.files$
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

function createSequentialBulkCommand<Row extends MailSelectionItem>({
  selection,
  pending$,
  activeDraft$,
  result$,
  remember$,
}: {
  readonly selection: MailBulkSelectionAdapter<Row>;
  readonly pending$: State<MailConfirmation<Row> | null>;
  readonly activeDraft$: State<MailDraftSignals | null>;
  readonly result$: State<MailResult | null>;
  readonly remember$?: RememberSelection;
}) {
  return command(
    async (
      { get, set },
      args: {
        readonly target: MailConfirmation<Row>;
        readonly drafts: readonly MailDraftSignals[];
        readonly counters: MutableMailCounters;
        readonly review: boolean;
      },
      signal: AbortSignal,
    ): Promise<boolean> => {
      const { target, drafts, counters, review } = args;
      const publishResult = () => {
        if (get(pending$) === target && !signal.aborted) {
          set(result$, { ...counters });
        }
      };
      let nextIndex = 0;
      let stopDispatch = false;
      let stoppedByRateLimit = false;
      const canDispatch = () => {
        return !stopDispatch && !signal.aborted && get(pending$) === target;
      };
      if (review && remember$ && canDispatch()) {
        await set(remember$, { type: "select", mails: drafts }, signal);
        signal.throwIfAborted();
      }
      while (canDispatch() && nextIndex < drafts.length) {
        const mail = target.mails[nextIndex]!;
        const draft = drafts[nextIndex++]!;
        set(activeDraft$, draft);
        const [step] = await Promise.allSettled([
          set(
            draft.mutate$,
            {
              action: target.action,
              canContinueBatch: canDispatch,
              reviewedMessageId: selectedGmailReviewId(mail),
            },
            signal,
          ),
        ]);
        signal.throwIfAborted();
        if (step.status === "rejected") {
          if (get(pending$) === target) {
            set(pending$, null);
          }
          throw step.reason;
        }
        if (get(pending$) !== target) {
          return false;
        }
        const recorded = recordBulkOutcome(counters, step.value);
        stopDispatch ||= recorded.stopDispatch;
        stoppedByRateLimit ||= recorded.stoppedByRateLimit;
        if (!recorded.keepSelected) {
          set(selection.deselectIds$, [draft.mailDraftId]);
          // A denial can be the last step. Persist it before publishing the
          // outcome, retaining retryable drafts even if later steps succeed.
          if (review && remember$) {
            await set(
              remember$,
              { type: "deselect", mailDraftId: draft.mailDraftId },
              signal,
            );
            signal.throwIfAborted();
          }
        }
        publishResult();
      }
      if (get(pending$) === target) {
        if (nextIndex < drafts.length) {
          counters.notStarted += drafts.length - nextIndex;
          publishResult();
        }
        set(pending$, null);
        // Do not trigger an immediate full-batch GET reload storm right after a 429.
        return !stoppedByRateLimit;
      }
      return false;
    },
  );
}

function createMailBulkConfirmCommand<Row extends MailSelectionItem>(options: {
  readonly registry: MailDraftCardSignalsRegistry;
  readonly selection: MailBulkSelectionAdapter<Row>;
  readonly refresh$: Command<void, [AbortSignal]>;
  readonly pending$: State<MailConfirmation<Row> | null>;
  readonly activeDraft$: State<MailDraftSignals | null>;
  readonly result$: State<MailResult | null>;
  readonly remember$?: RememberSelection;
}) {
  const { registry, refresh$, pending$, activeDraft$ } = options;
  const runServerBatchSend$ = createServerBatchSendCommand(options);
  const runSequential$ = createSequentialBulkCommand(options);
  const running$ = state(false);

  const confirm$ = command(async ({ get, set }, ownerSignal: AbortSignal) => {
    const target = get(pending$);
    if (!target || get(running$)) {
      return;
    }
    ownerSignal.throwIfAborted();
    // Only the confirmed write and its outcome tracking outlive the view.
    // Registry subscriptions and any follow-up reads still belong to it.
    const signal = get(rootSignal$);
    signal.throwIfAborted();
    set(running$, true);
    const counters: MutableMailCounters = {
      succeeded: 0,
      queued: 0,
      failed: 0,
      awaitingConfirmation: 0,
      skipped: 0,
      notStarted: 0,
    };
    const retire = () => {
      set(running$, false);
      set(activeDraft$, null);
      if (get(pending$) === target) {
        set(pending$, null);
      }
    };
    signal.addEventListener("abort", retire, { once: true });

    const drafts = set(
      registerBatchDrafts$,
      registry,
      target.mails,
      ownerSignal,
    );
    // A stale browser switch must never downgrade a server-reviewed selection.
    const review =
      target.action === "send" &&
      (target.mails.some((mail) => {
        return selectedGmailReviewId(mail) !== undefined;
      }) ||
        (target.mails.some((mail) => {
          return (mail.provider ?? mail.draft?.provider) === "gmail";
        }) &&
          (await get(featureSwitches$))[
            FeatureSwitchKey.GoogleOAuthRemediation
          ]));
    signal.throwIfAborted();

    const [settled] = await Promise.allSettled([
      target.action === "send" && !review
        ? set(
            runServerBatchSend$,
            { target, drafts, counters },
            ownerSignal,
            signal,
          )
        : set(runSequential$, { target, drafts, counters, review }, signal),
    ]);
    signal.removeEventListener("abort", retire);
    set(running$, false);
    set(activeDraft$, null);
    if (signal.aborted) {
      signal.throwIfAborted();
    }
    if (settled.status === "rejected") {
      throw settled.reason;
    }
    if (settled.value === true) {
      set(refresh$, ownerSignal);
    }
  });
  return {
    confirm$,
    running$: computed((get) => {
      return get(running$);
    }),
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.activeDraft$.result.gmailAttachments.files$
export function createMailBulkSignals<Row extends MailSelectionItem>(
  registry: MailDraftCardSignalsRegistry,
  selection: MailBulkSelectionAdapter<Row>,
  refresh$: Command<void, [AbortSignal]>,
  pending$: State<MailConfirmation<Row> | null>,
  {
    result$,
    remember$,
  }: {
    result$: State<MailResult | null>;
    remember$?: RememberSelection;
  },
) {
  const resetOperation$ = resetSignal();
  const activeDraft$ = state<MailDraftSignals | null>(null);
  const approval$ = computed((get): GmailReview | null => {
    const active = get(activeDraft$);
    return active ? get(active.approval$) : null;
  });

  const denyApproval$ = command(
    async ({ get, set }, requestId: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      const review = get(approval$);
      if (
        !review?.workspaceApproval ||
        review.approval.requestId !== requestId
      ) {
        return;
      }
      const choice = review.workspaceApproval.deny.value;
      const draft = get(activeDraft$);
      if (!remember$ || !draft || get(pending$)?.action !== "send") {
        await review.choose(choice);
        signal.throwIfAborted();
        return;
      }
      // A failed or interrupted denial must not reselect the draft on the
      // next edit or reload. The provider response still owns the outcome.
      set(selection.deselectIds$, [draft.mailDraftId]);
      await Promise.all([
        set(
          remember$,
          { type: "deselect", mailDraftId: draft.mailDraftId },
          signal,
        ),
        review.choose(choice),
      ]);
    },
  );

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
        set(pending$, { action, mails });
        set(result$, null);
      }
    },
  );
  const prepare$ = command(
    async ({ set }, action: ThreadMailAction, signal: AbortSignal) => {
      const ids = await set(selection.readSelectedIds$, signal);
      signal.throwIfAborted();
      await set(prepareMails$, action, ids, signal);
    },
  );
  const cancel$ = command(({ set }) => {
    // Cancellation retires the queue, not the provider write. A request already
    // in flight keeps its shared unknown/readback-required state.
    set(resetOperation$);
    set(activeDraft$, null);
    set(pending$, null);
  });
  const { confirm$, running$ } = createMailBulkConfirmCommand({
    remember$,
    registry,
    selection,
    refresh$,
    pending$,
    activeDraft$,
    result$,
  });
  return {
    prepare$,
    prepareMails$,
    cancel$,
    confirm$,
    running$,
    approval$,
    denyApproval$,
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.gmailAttachments.files$
    activeDraft$: computed((get) => {
      return get(activeDraft$);
    }),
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
    const params = get(panelSearchParams$);
    return params.get("pnl_threadId") === threadId
      ? (params.get("pnl_mailQuery") ?? "")
      : "";
  });
  const filter$ = computed((get): ThreadMailFilter => {
    const params = get(panelSearchParams$);
    const filter =
      params.get("pnl_threadId") === threadId
        ? params.get("pnl_mailFilter")
        : null;
    return filter === "draft" || filter === "sent" ? filter : "all";
  });
  const setQuery$ = command(({ get, set }, query: string) => {
    const params = threadMailParams(get(panelSearchParams$), threadId, {
      view: "list",
    });
    if (query) {
      params.set("pnl_mailQuery", query);
    } else {
      params.delete("pnl_mailQuery");
    }
    set(replacePanelParams$, params);
  });
  const setFilter$ = command(({ get, set }, filter: ThreadMailFilter) => {
    const params = threadMailParams(get(panelSearchParams$), threadId, {
      view: "list",
    });
    if (filter === "all") {
      params.delete("pnl_mailFilter");
    } else {
      params.set("pnl_mailFilter", filter);
    }
    set(replacePanelParams$, params);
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
  open$: Computed<boolean>,
  registry: MailDraftCardSignalsRegistry,
) {
  const reloadVersion$ = state(0);
  const mails$ = computed(
    async (get): Promise<readonly ThreadMailSummary[]> => {
      get(reloadVersion$);
      if (!get(open$)) {
        return [];
      }
      return await get(registry.reads$).list.request({
        client: get(apiClient$),
        id: threadId,
      });
    },
  );
  const refresh$ = command(({ set }, _signal?: AbortSignal) => {
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });
  return { mails$, refresh$ };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.activeDraft$.result.gmailAttachments.files$
export function createThreadMailSignals(
  threadId: string,
  registry: MailDraftCardSignalsRegistry,
) {
  const location = createMailLocationSignals(threadId);
  const pending$ = state<MailConfirmation<ThreadMailSummary> | null>(null);
  const result$ = state<MailResult | null>(null);
  const { mails$, refresh$ } = createThreadMailSourceSignals(
    threadId,
    location.open$,
    registry,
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
  const filteredDrafts$ = computed(async (get) => {
    return (await get(filtered$)).filter(isReadyMail);
  });
  const selection = createThreadMailSelectionSignals(
    mails$,
    filteredDrafts$,
    pending$,
    result$,
  );
  const bulk = createMailBulkSignals(
    registry,
    selection.adapter,
    refresh$,
    pending$,
    {
      result$,
    },
  );
  return {
    ...location,
    bindReads$: registry.bindReads$,
    refresh$,
    filtered$,
    filteredDrafts$,
    mails$: selection.mails$,
    selectedMails$: selection.selectedMails$,
    selectedDrafts$: selection.selectedDrafts$,
    select$: selection.select$,
    selectAll$: selection.selectAll$,
    selected$: computed((get) => {
      return get(selection.selected$);
    }),
    ...bulk,
    result$: computed((get) => {
      return get(result$);
    }),
    listRef$: createMailListRef(),
  };
}

export type ThreadMailSignals = ReturnType<typeof createThreadMailSignals>;
