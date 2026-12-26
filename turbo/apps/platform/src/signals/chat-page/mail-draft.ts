import { createGmailPreviewAttachments } from "./gmail-preview-attachments.ts";
import { createGmailReview, type GmailReview } from "./gmail-reviewed-send.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import pLimit, { type LimitFunction } from "p-limit";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  MailAttachment,
  MailDraft,
  MailInlineImage,
  SendMailDraftBatchItem,
} from "@okouai/api-contracts/contracts/mail";
import {
  GMAIL_DRAFT_READ_TIMEOUT_CODE,
  MAIL_RATE_LIMITED_CODE,
  type MailReviewDraft,
} from "@okouai/api-contracts/validators/mail";
import { mailDraftChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { toast } from "@okouai/ui/components/ui/sonner";
import { object, string, unknown } from "zod";

import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { ApiError } from "../../lib/api-error.ts";
import { mailReviewRecovery$ } from "../external/feature-switch.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { createGmailBounceAccess } from "./gmail-bounce-access.ts";
import { resetSignal } from "../utils.ts";
import {
  createTextPreviewComputedFromBlob,
  type TextPreviewComputed,
} from "../text-preview.ts";
import { isConnectorChangedPayloadFor } from "../connector-change.ts";
import { setAblyInvalidationLoop$, setAblyPayloadLoop$ } from "../realtime.ts";
import {
  parseMailDraftUrl,
  type MailDraftDescriptor,
} from "./mail-draft-url.ts";

export { parseMailDraftUrl, type MailDraftDescriptor };

const MAX_CONCURRENT_DRAFT_READS = 8;
const MAIL_DRAFT_CHANGED_PREFIX = "mailDraftChanged:";
const mailNoticeSchema = object({ name: string().nullable(), data: unknown() });

/** The connectors a mail draft can be waiting for. */
export const MAIL_CONNECTOR_SLUGS = [
  "gmail",
  "google-gmail-mcp",
  "outlook-mail",
] as const;

export function parseMailDraftChangedId(notice: unknown): string | null {
  const parsed = mailNoticeSchema.safeParse(notice);
  if (
    !parsed.success ||
    !parsed.data.name?.startsWith(MAIL_DRAFT_CHANGED_PREFIX)
  ) {
    return null;
  }
  const id = parsed.data.name.slice(MAIL_DRAFT_CHANGED_PREFIX.length).trim();
  return id ? id.toLowerCase() : null;
}

export function isMailConnectorChange(payload: unknown): boolean {
  return MAIL_CONNECTOR_SLUGS.some((connectorSlug) => {
    return isConnectorChangedPayloadFor(payload, connectorSlug);
  });
}

interface MailAttachmentPartPreview {
  readonly attachment: MailAttachment;
  /** Object URL of the fetched part; null when the part no longer exists. */
  readonly url: string | null;
  readonly text$: TextPreviewComputed | undefined;
}

export interface MailInlineImagePreview {
  readonly image: MailInlineImage;
  /** Object URL of the fetched part; null when the part no longer exists. */
  readonly url: string | null;
}

/**
 * Fetched part previews joined onto the draft's own attachment and inline
 * image lists. The part lookup happens here, so the sidebar walks these lists
 * directly instead of resolving parts by id while rendering.
 */
export interface MailAttachmentPreviews {
  readonly attachments: readonly MailAttachmentPartPreview[];
  readonly inlineImages: readonly MailInlineImagePreview[];
}

/**
 * Product-visible domain outcome for this tab's send/discard actions.
 * - "unknown": provider write outcome is uncertain; blocks resending even if
 *   readback still says "draft", until the server confirms "sent" or "deleted".
 * - "queued": server accepted the draft into the background send queue; cleared
 *   when Ably `mailDraftChanged` triggers a fresh read.
 * - "failed": server rejected the last batch send attempt for this draft.
 * - "deleted": confirmed local discard, kept so batch rows can render Discarded.
 */
export type MailDraftOutcome = "queued" | "failed" | "unknown" | "deleted";

export interface MailDraftMutationResult {
  readonly action: "send" | "delete";
  readonly outcome:
    | "sent"
    | "queued"
    | "deleted"
    | "failed"
    | "rate_limited"
    | "not_started"
    | "unknown"
    | "skipped";
  readonly error?: unknown;
}

export function isGmailDraftTimeout(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.code === GMAIL_DRAFT_READ_TIMEOUT_CODE
  );
}

function isMailRateLimitedError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.code === MAIL_RATE_LIMITED_CODE &&
    (error.status === 400 || error.status === 409 || error.status === 429)
  );
}

type MailDraftMutationRequest = {
  readonly action: "send" | "delete";
} & (
  | { readonly visibleDraft: MailDraft; readonly canContinueBatch?: never }
  | {
      readonly canContinueBatch: () => boolean;
      readonly reviewedMessageId: string | undefined;
    }
);

// A regular Gmail draft also has a message ID. Only a reviewed preview binds
// that ID to the MCP action the user saw.
export function gmailReviewId(
  draft: Pick<MailReviewDraft, "gmailReview" | "gmailMessageId">,
) {
  return draft.gmailReview === "ready" ? draft.gmailMessageId : undefined;
}

export interface MailDraftSignals extends MailDraftDescriptor {
  /** Present only when the mail is displayed inside a chat. */
  readonly threadId: string | undefined;
  readonly draft$: Computed<Promise<MailDraft | null>>;
  readonly gmailAttachments: ReturnType<typeof createGmailPreviewAttachments>;
  readonly attachmentPreviews$: Computed<Promise<MailAttachmentPreviews>>;
  readonly syncDetails$: Command<void, [AbortSignal | null]>;
  readonly reloadDraft$: Command<void, [reason?: "connector"]>;
  /** Advances each time this draft is marked for a fresh read. */
  readonly reloadVersion$: Computed<number>;
  /** Re-read this draft after provider edits or mail connector changes. */
  readonly subscribeChanges$: Command<void, [AbortSignal]>;
  readonly bounceAccess: ReturnType<typeof createGmailBounceAccess>;
  /** Shared across single cards, batch rows and their panels. */
  readonly approval$: Computed<GmailReview | null>;
  readonly outcome$: Computed<MailDraftOutcome | null>;
  readonly writableDraft$: Computed<Promise<MailDraft | null>>;
  readonly writing$: Computed<MailDraftMutationRequest["action"] | null>;
  readonly mutate$: Command<
    Promise<MailDraftMutationResult>,
    [MailDraftMutationRequest, AbortSignal]
  >;
  readonly beginBatchSend$: Command<boolean, []>;
  readonly applyBatchSendItem$: Command<
    MailDraftMutationResult,
    [SendMailDraftBatchItem]
  >;
  readonly markBatchSendInterrupted$: Command<void, []>;
  readonly delete$: Command<Promise<boolean>, [MailDraft, AbortSignal]>;
  readonly readGmail$: Command<Promise<void>, [AbortSignal]>;
  readonly send$: Command<Promise<void>, [MailDraft, AbortSignal]>;
}

function reviewStatuses(recoverAccess = false): (200 | 403 | 404)[] {
  return recoverAccess ? [200, 403, 404] : [200, 404];
}

// Chat, standalone review, the mail list and the selected review each
// bind these requests once. A draft may start later, after pLimit admits it.
function mailRequests(createClient: ApiClientFactory, signal: AbortSignal) {
  return {
    recoverAccess: false,
    async draft(mailDraftId: string, recoverAccess: boolean) {
      signal.throwIfAborted();
      const response = await accept(
        createClient(mailContract).getDraft({
          params: { mailDraftId },
          fetchOptions: { signal },
        }),
        reviewStatuses(recoverAccess),
        signal,
        {
          expectedErrors: { 409: [GMAIL_DRAFT_READ_TIMEOUT_CODE] },
          showExpectedErrorToast: false,
        },
      );
      signal.throwIfAborted();
      return response.status === 200 ? response.body.mailDraft : null;
    },
    async batch(batchId: string, recoverAccess: boolean) {
      signal.throwIfAborted();
      const response = await accept(
        createClient(mailContract).getBatch({
          params: { batchId },
          fetchOptions: { signal },
        }),
        reviewStatuses(recoverAccess),
        signal,
      );
      signal.throwIfAborted();
      return response.status === 200 ? response.body : null;
    },
    async list(threadId: string) {
      signal.throwIfAborted();
      const response = await accept(
        createClient(mailContract).listThreadMail({
          params: { threadId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      return response.body.mails;
    },
  };
}
export type MailReads = ReturnType<typeof mailRequests>;

// Chat previews can outlive a route. A panel binds its own shorter lifetime
// without losing provider outcomes when the member navigates back.
const appReads$ = state<MailReads | null>(null);
export const setupMailReads$ = command(({ get, set }, signal: AbortSignal) => {
  set(appReads$, mailRequests(get(apiClient$), signal));
});
const sharedReads$ = computed((get) => {
  const reads = get(appReads$);
  if (!reads) {
    throw new Error("Mail reads require application bootstrap");
  }
  return reads;
});

function attachmentRequests(
  createClient: ApiClientFactory,
  mailDraftId: string,
  signal: AbortSignal,
) {
  const client = createClient(mailContract);
  return {
    async part(partId: string, draft: MailDraft) {
      signal.throwIfAborted();
      const response = await accept(
        client.getAttachment({
          params: { mailDraftId, partId },
          fetchOptions: {
            signal,
            // A replacement Gmail message can reuse the previous MIME part ID.
            cache:
              draft.provider === "gmail" &&
              (draft.status === "draft" || draft.status === "queued")
                ? "no-cache"
                : "default",
          },
        }),
        [200, 404],
        signal,
      );
      signal.throwIfAborted();
      return response;
    },
  };
}

// Only standalone review links handle a denial like a missing resource.
// Never surface the API error body or change how a chat or a write fails.
export const standaloneMailReads$ = computed((get) => {
  return { ...get(sharedReads$), recoverAccess: get(mailReviewRecovery$) };
});

export type MailDraftCardSignalsRegistry = CardSignalsRegistry<
  MailDraftDescriptor,
  MailDraftSignals
> & {
  readonly reads$: Computed<MailReads>;
  readonly bindReads$: Command<void, [AbortSignal]>;
};

export const deleteStandaloneMailDraft$: Command<
  Promise<void>,
  [MailDraftSignals, MailDraft, AbortSignal]
> = command(
  async (
    { set },
    draft: MailDraftSignals,
    visibleDraft: MailDraft,
    signal: AbortSignal,
  ) => {
    await set(draft.delete$, visibleDraft, signal);
  },
);

function createAttachmentPreviews(
  descriptor: MailDraftDescriptor,
  draft$: Computed<Promise<MailDraft | null>>,
) {
  const attachmentObjectUrls = new Map<string, string>();
  const attachmentScope$ = state<ReturnType<typeof attachmentRequests> | null>(
    null,
  );
  let loadVersion = 0;
  const revokeAttachmentObjectUrls = () => {
    for (const url of attachmentObjectUrls.values()) {
      URL.revokeObjectURL(url);
    }
    attachmentObjectUrls.clear();
  };
  const releaseAttachmentObjectUrls = () => {
    loadVersion += 1;
    revokeAttachmentObjectUrls();
  };
  const attachmentPreviews$ = computed(
    async (get): Promise<MailAttachmentPreviews> => {
      const reads = get(attachmentScope$);
      if (!reads) {
        return { attachments: [], inlineImages: [] };
      }
      const currentLoadVersion = ++loadVersion;
      const draftPromise = get(draft$);
      const draft = await draftPromise;
      if (currentLoadVersion !== loadVersion || !draft || draft.gmailReview) {
        return { attachments: [], inlineImages: [] };
      }
      const attachments = draft?.version === 3 ? draft.attachments : [];
      const attachmentPartIds = new Set(
        attachments.flatMap((attachment) => {
          return attachment.partId ? [attachment.partId] : [];
        }),
      );
      const partIds = Array.from(
        new Set([
          ...(draft?.inlineImages ?? []).map((image) => {
            return image.partId;
          }),
          ...attachmentPartIds,
        ]),
      );
      const responses = await Promise.all(
        partIds.map(async (partId) => {
          const response = await reads.part(partId, draft);
          return { partId, response };
        }),
      );
      if (currentLoadVersion !== loadVersion) {
        return { attachments: [], inlineImages: [] };
      }
      revokeAttachmentObjectUrls();
      const urlByPartId = new Map<string, string | null>();
      const textByPartId = new Map<string, TextPreviewComputed>();
      for (const { partId, response } of responses) {
        if (response.status === 404) {
          urlByPartId.set(partId, null);
          continue;
        }
        const url = URL.createObjectURL(response.body);
        attachmentObjectUrls.set(partId, url);
        urlByPartId.set(partId, url);
        if (attachmentPartIds.has(partId)) {
          textByPartId.set(
            partId,
            createTextPreviewComputedFromBlob(response.body),
          );
        }
      }
      return {
        attachments: attachments.map((attachment) => {
          const partId = attachment.partId;
          return {
            attachment,
            url: partId ? (urlByPartId.get(partId) ?? null) : null,
            text$: partId ? textByPartId.get(partId) : undefined,
          };
        }),
        inlineImages: (draft?.inlineImages ?? []).map((image) => {
          return { image, url: urlByPartId.get(image.partId) ?? null };
        }),
      };
    },
  );
  const prepareAttachments$ = command(({ get, set }, signal: AbortSignal) => {
    const scope = attachmentRequests(
      get(apiClient$),
      descriptor.mailDraftId,
      signal,
    );
    set(attachmentScope$, scope);
    signal.addEventListener(
      "abort",
      () => {
        releaseAttachmentObjectUrls();
        set(attachmentScope$, null);
      },
      { once: true },
    );
  });
  return { attachmentPreviews$, prepareAttachments$ };
}

function isWritableDraft(draft: MailReviewDraft): boolean {
  return (
    draft.status === "draft" &&
    draft.detailAvailable &&
    draft.accessStatus !== "reconnect"
  );
}

export function isMailDraftReady(draft: MailReviewDraft | null): boolean {
  return (
    draft !== null &&
    isWritableDraft(draft) &&
    draft.to.length + draft.cc.length + draft.bcc.length > 0
  );
}

function canMutateDraft(draft: MailDraft, request: MailDraftMutationRequest) {
  // A single action belongs to the exact snapshot on screen. A batch
  // rereads each member, so it compares the reviewed provider revision.
  const matches = request.canContinueBatch
    ? request.reviewedMessageId === gmailReviewId(draft)
    : request.visibleDraft === draft;
  return (
    matches &&
    (request.action === "send"
      ? isMailDraftReady(draft)
      : isWritableDraft(draft))
  );
}

function mailActionError(response: {
  readonly status: number;
  readonly body: {
    readonly error: { readonly message: string; readonly code: string };
  };
}) {
  const { message, code } = response.body.error;
  return new ApiError(message, code, response.status);
}

function classifyMutationRejection(
  action: "send" | "delete",
  error: unknown,
): {
  readonly outcome: "rate_limited" | "failed" | "unknown";
  readonly reload: boolean;
} {
  if (action === "send" && isMailRateLimitedError(error)) {
    // Confirmed not accepted by the provider; keep retryable and skip
    // immediate GET reload to avoid amplifying rate limits.
    return { outcome: "rate_limited", reload: false };
  }
  const confirmedFailure =
    error instanceof ApiError && [400, 401, 403, 404].includes(error.status);
  return {
    outcome: confirmedFailure ? "failed" : "unknown",
    reload: true,
  };
}

function isLockedOutcome(outcome: MailDraftOutcome | null): boolean {
  return outcome === "unknown" || outcome === "queued" || outcome === "deleted";
}

// The panel may replace its read registry while a provider write is unresolved.
// Keep just the non-empty write fields by draft ID, never the draft or its subscriptions.
function createWriteField<T extends string>() {
  const values$ = state<ReadonlyMap<string, T>>(new Map());
  return (id: string) => {
    const value$ = computed((get) => {
      return get(values$).get(id) ?? null;
    });
    const update$ = command(({ get, set }, value: T | null) => {
      if (get(value$) === value) {
        return;
      }
      const next = new Map(get(values$));
      if (value === null) {
        next.delete(id);
      } else {
        next.set(id, value);
      }
      set(values$, next);
    });
    return { value$, update$ };
  };
}

export function createMailWriteState() {
  const writing = createWriteField<MailDraftMutationRequest["action"]>();
  const outcome = createWriteField<MailDraftOutcome>();
  return (id: string) => {
    const { value$: writing$, update$: setWriting$ } = writing(id);
    const { value$: outcome$, update$: setOutcome$ } = outcome(id);
    return { writing$, outcome$, setWriting$, setOutcome$ };
  };
}

type MailWriteState = ReturnType<typeof createMailWriteState>;

interface MailDraftMutationContext extends ReturnType<MailWriteState> {
  readonly descriptor: MailDraftDescriptor;
  readonly draft$: Computed<Promise<MailDraft | null>>;
  readonly reloadDraft$: Command<void, []>;
  readonly reviewed: ReturnType<typeof createGmailReview>;
}

function createPerformMutationCommand(context: MailDraftMutationContext) {
  const { draft$, setWriting$, setOutcome$, reloadDraft$, reviewed } = context;

  const commitWriteResult$ = command(
    (
      { set },
      action: "send" | "delete",
      write: Awaited<ReturnType<typeof reviewed.write$.write>>,
    ): MailDraftMutationResult => {
      if (
        write.status !== 200 &&
        write.status !== 204 &&
        write.status !== "declined"
      ) {
        const error = mailActionError(write);
        const classified = classifyMutationRejection(action, error);
        if (
          classified.outcome === "unknown" ||
          classified.outcome === "failed"
        ) {
          set(setOutcome$, classified.outcome);
        }
        if (classified.reload) {
          set(reloadDraft$);
        }
        return { action, outcome: classified.outcome, error };
      }
      if (write.status === "declined") {
        return { action, outcome: "skipped" };
      }
      if (
        write.status === 204 ||
        (action === "delete" && write.body.mailDraft.gmailReview === "trashed")
      ) {
        set(setOutcome$, "deleted");
        set(reloadDraft$);
        return { action, outcome: "deleted" };
      }
      const updated = write.body.mailDraft;
      if (updated.status === "sent") {
        set(setOutcome$, null);
        set(reloadDraft$);
        return { action, outcome: "sent" };
      }
      if (updated.status === "queued") {
        set(setOutcome$, "queued");
        return { action, outcome: "queued" };
      }
      set(setOutcome$, "unknown");
      set(reloadDraft$);
      return { action, outcome: "unknown" };
    },
  );

  return command(
    async (
      { get, set },
      request: MailDraftMutationRequest,
      signal: AbortSignal,
    ): Promise<MailDraftMutationResult> => {
      const { action, canContinueBatch } = request;
      // Once confirmed, each sequential write must revalidate its provider
      // revision even if the list that selected it has already unmounted.
      let dispatched = false;
      using _write = {
        [Symbol.dispose]() {
          // A transport error or cancellation after dispatch cannot prove
          // the provider did not act. Keep the shared lock across remounts.
          if (dispatched) {
            set(setOutcome$, "unknown");
            if (!signal.aborted) {
              set(reloadDraft$);
            }
          }
          set(setWriting$, null);
        },
      };
      let draft: MailDraft | null;
      if (canContinueBatch) {
        const read = await accept(
          get(apiClient$)(mailContract).getDraft({
            params: { mailDraftId: context.descriptor.mailDraftId },
            fetchOptions: { signal },
          }),
          [200, 400, 401, 403, 404, 409, 429],
          signal,
        );
        signal.throwIfAborted();
        if (!canContinueBatch()) {
          return { action, outcome: "not_started" };
        }
        if (read.status !== 200 && read.status !== 404) {
          const error = mailActionError(read);
          const outcome =
            action === "send" && isMailRateLimitedError(error)
              ? "rate_limited"
              : "failed";
          return { action, outcome, error };
        }
        draft = read.status === 200 ? read.body.mailDraft : null;
      } else {
        draft = await get(draft$);
        signal.throwIfAborted();
      }
      if (!draft || !canMutateDraft(draft, request)) {
        return { action, outcome: "skipped" };
      }
      dispatched = true;
      const write = await set(reviewed.write$, action, draft, signal);
      signal.throwIfAborted();
      const result = set(commitWriteResult$, action, write);
      dispatched = false;
      return result;
    },
  );
}

function createBatchItemCommands(context: MailDraftMutationContext) {
  const { writing$, outcome$, setWriting$, setOutcome$, reloadDraft$ } =
    context;

  const beginBatchSend$ = command(({ get, set }): boolean => {
    const currentOutcome = get(outcome$);
    if (isLockedOutcome(currentOutcome) || get(writing$)) {
      return false;
    }
    set(setWriting$, "send");
    if (currentOutcome === "failed") {
      set(setOutcome$, null);
    }
    return true;
  });

  const applyBatchSendItem$ = command(
    ({ set }, item: SendMailDraftBatchItem): MailDraftMutationResult => {
      set(setWriting$, null);
      if (item.outcome === "sent") {
        set(setOutcome$, null);
        set(reloadDraft$);
        return { action: "send", outcome: "sent" };
      }
      if (item.outcome === "deleted") {
        set(setOutcome$, "deleted");
        set(reloadDraft$);
        return { action: "send", outcome: "deleted" };
      }
      if (item.outcome === "queued") {
        set(setOutcome$, "queued");
        return { action: "send", outcome: "queued" };
      }
      if (item.outcome === "sending") {
        set(setOutcome$, "unknown");
        set(reloadDraft$);
        return { action: "send", outcome: "unknown" };
      }
      if (item.outcome === "failed") {
        set(setOutcome$, "failed");
      }
      return {
        action: "send",
        outcome: item.outcome,
        ...(item.message ? { error: new Error(item.message) } : {}),
      };
    },
  );

  const markBatchSendInterrupted$ = command(({ set }) => {
    set(setWriting$, null);
    set(setOutcome$, "unknown");
  });

  return {
    beginBatchSend$,
    applyBatchSendItem$,
    markBatchSendInterrupted$,
  };
}

function createMailDraftMutations(context: MailDraftMutationContext) {
  const { draft$, outcome$, writing$, setWriting$, setOutcome$ } = context;
  const writableDraft$ = computed(async (get) => {
    if (isLockedOutcome(get(outcome$))) {
      return null;
    }
    const draft = await get(draft$);
    return draft && isWritableDraft(draft) ? draft : null;
  });

  const perform$ = createPerformMutationCommand(context);
  const mutate$ = command(
    (
      { get, set },
      request: MailDraftMutationRequest,
      signal: AbortSignal,
    ): Promise<MailDraftMutationResult> => {
      signal.throwIfAborted();
      const { action, canContinueBatch } = request;
      if (canContinueBatch && !canContinueBatch()) {
        return Promise.resolve({ action, outcome: "not_started" });
      }
      const currentOutcome = get(outcome$);
      if (isLockedOutcome(currentOutcome) || get(writing$)) {
        return Promise.resolve({ action, outcome: "skipped" });
      }
      if (currentOutcome === "failed") {
        set(setOutcome$, null);
      }
      set(setWriting$, action);
      return set(perform$, request, signal);
    },
  );

  const delete$ = command(
    async (
      { set },
      visibleDraft: MailDraft,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const result = await set(
        mutate$,
        { action: "delete", visibleDraft },
        signal,
      );
      if (result.error) {
        throw result.error;
      }
      return result.outcome === "deleted";
    },
  );

  const send$ = command(
    async (
      { set },
      visibleDraft: MailDraft,
      signal: AbortSignal,
    ): Promise<void> => {
      const result = await set(
        mutate$,
        { action: "send", visibleDraft },
        signal,
      );
      if (result.error) {
        throw result.error;
      }
      if (result.outcome === "sent") {
        toast.success(
          i18n.t(($) => {
            return $.chat.mail.sentToast;
          }),
        );
      }
    },
  );

  return {
    writableDraft$,
    mutate$,
    writing$,
    ...createBatchItemCommands(context),
    delete$,
    send$,
  };
}

function createMailDetails(
  descriptor: MailDraftDescriptor,
  draft$: MailDraftSignals["draft$"],
  reloadVersion$: MailDraftSignals["reloadVersion$"],
  limitReads: LimitFunction,
  gmailAttachments: MailDraftSignals["gmailAttachments"],
) {
  const { attachmentPreviews$, prepareAttachments$ } = createAttachmentPreviews(
    descriptor,
    draft$,
  );
  const bounceAccess = createGmailBounceAccess(
    descriptor.mailDraftId,
    draft$,
    reloadVersion$,
    limitReads,
  );
  const resetDetails$ = resetSignal();
  const syncDetails$ = command(({ set }, owner: AbortSignal | null) => {
    if (!owner) {
      set(resetDetails$);
      return;
    }
    owner.throwIfAborted();
    const signal = set(resetDetails$, owner);
    set(prepareAttachments$, signal);
    set(bounceAccess.syncAccess$, signal);
    signal.addEventListener(
      "abort",
      () => {
        set(bounceAccess.syncAccess$, null);
        set(gmailAttachments.release$);
      },
      { once: true },
    );
  });

  return { bounceAccess, attachmentPreviews$, syncDetails$ };
}

export function createMailDraftSignals(
  descriptor: MailDraftDescriptor,
  threadId?: string,
  limitReads: LimitFunction = pLimit(MAX_CONCURRENT_DRAFT_READS),
  reads$: MailDraftCardSignalsRegistry["reads$"] = standaloneMailReads$,
  writes = createMailWriteState(),
): MailDraftSignals {
  const draftReloadVersion$ = state(0);
  const gmailAttachments = createGmailPreviewAttachments(
    descriptor.mailDraftId,
  );
  const write = writes(descriptor.mailDraftId.toLowerCase());
  const { outcome$, setOutcome$ } = write;
  const reviewed = createGmailReview(descriptor.mailDraftId);
  const approvedRead$ = state<MailDraft | null>(null);

  const draft$ = computed(async (get): Promise<MailDraft | null> => {
    get(draftReloadVersion$);
    const approved = get(approvedRead$);
    if (approved) {
      return approved;
    }
    const reads = get(reads$);
    return await limitReads(() => {
      return reads.draft(descriptor.mailDraftId, reads.recoverAccess);
    });
  });

  const readGmail$ = command(async ({ get, set }, signal: AbortSignal) => {
    const version = get(draftReloadVersion$);
    const draft = await get(draft$);
    signal.throwIfAborted();
    if (
      draft?.provider !== "gmail" ||
      draft.gmailReview !== "approval" ||
      version !== get(draftReloadVersion$)
    ) {
      return;
    }
    const result = await set(reviewed.review$, "read", draft, signal);
    signal.throwIfAborted();
    if (result.status !== 200 && result.status !== 204) {
      throw mailActionError(result);
    }
    if (result.status === 200 && version === get(draftReloadVersion$)) {
      set(approvedRead$, result.body.mailDraft);
      set(draftReloadVersion$, version + 1);
    }
  });

  const reloadDraft$ = command(({ get, set }, reason?: "connector") => {
    set(approvedRead$, null);
    // The connector notice also completes the current attachment OAuth flow.
    if (reason !== "connector") {
      set(gmailAttachments.release$);
    }
    // Preserve uncertain-send lock ("unknown"), local discard ("deleted"),
    // and last failed outcome ("failed") across readbacks; clear "queued" so
    // Ably `mailDraftChanged` reflects the server's delivered status.
    if (get(outcome$) === "queued") {
      set(setOutcome$, null);
    }
    set(draftReloadVersion$, (version) => {
      return version + 1;
    });
  });

  const reloadOnConnectorChange$ = command(
    ({ set }, payload: unknown): boolean => {
      if (isMailConnectorChange(payload)) {
        set(reloadDraft$, "connector");
      }
      return false;
    },
  );

  const subscribeChanges$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: mailDraftChangedEvent(descriptor.mailDraftId),
        invalidations: [reloadDraft$],
      },
      signal,
    );
    set(
      setAblyPayloadLoop$,
      {
        scope: "member",
        topic: "connector:changed",
        loopCommand$: reloadOnConnectorChange$,
      },
      signal,
    );
  });

  const mutations = createMailDraftMutations({
    descriptor,
    draft$,
    ...write,
    reloadDraft$,
    reviewed,
  });
  const reloadVersion$ = computed((get) => {
    return get(draftReloadVersion$);
  });

  return {
    mailDraftId: descriptor.mailDraftId,
    originalUrl: descriptor.originalUrl,
    href: descriptor.href,
    threadId,
    draft$,
    ...createMailDetails(
      descriptor,
      draft$,
      reloadVersion$,
      limitReads,
      gmailAttachments,
    ),
    gmailAttachments,
    reloadDraft$,
    reloadVersion$,
    subscribeChanges$,
    approval$: reviewed.approval$,
    readGmail$,
    outcome$,
    ...mutations,
  };
}

export function createMailDraftCardSignalsRegistry(
  threadId?: string,
  writes = createMailWriteState(),
): MailDraftCardSignalsRegistry {
  // All cards in a review share a mailbox read budget, including off-page drafts.
  const limitReads = pLimit(MAX_CONCURRENT_DRAFT_READS);
  const byId = new Map<string, MailDraftSignals>();

  const onDraftNotice$ = command(({ set }, notice: unknown): boolean => {
    const mailDraftId = parseMailDraftChangedId(notice);
    if (mailDraftId) {
      const target = byId.get(mailDraftId);
      if (target) {
        set(target.reloadDraft$);
      }
    }
    return false;
  });

  const onConnectorNotice$ = command(({ set }, payload: unknown): boolean => {
    if (isMailConnectorChange(payload)) {
      for (const signals of byId.values()) {
        set(signals.reloadDraft$, "connector");
      }
    }
    return false;
  });

  // One shared listener on the credential channel + one on connector:changed
  // covers every draft in this registry regardless of how many exist.
  const subscribeAll$ = command(({ set }, signal: AbortSignal) => {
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

  const requests$ = state<MailReads | null>(null);
  const reads$ = computed((get) => {
    return get(requests$) ?? get(sharedReads$);
  });
  const registry = createCardSignalsRegistry(
    (descriptor: MailDraftDescriptor) => {
      return descriptor.mailDraftId.toLowerCase();
    },
    (descriptor) => {
      const signals = createMailDraftSignals(
        descriptor,
        threadId,
        limitReads,
        reads$,
        writes,
      );
      byId.set(signals.mailDraftId, signals);
      return signals;
    },
    subscribeAll$,
  );
  return {
    ...registry,
    reads$,
    bindReads$: command(({ get, set }, signal: AbortSignal) => {
      set(requests$, mailRequests(get(apiClient$), signal));
    }),
  };
}
