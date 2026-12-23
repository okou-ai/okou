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
import { apiClient$ } from "../api-client.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { createGmailBounceAccess } from "./gmail-bounce-access.ts";
import { onRef } from "../utils.ts";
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

interface MailDraftMutationRequest {
  readonly action: "send" | "delete";
  readonly canProceed?: () => boolean;
  readonly reviewedMessageId: string | undefined;
}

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
  readonly attachmentPreviews$: Computed<Promise<MailAttachmentPreviews>>;
  readonly setAttachmentScopeRef$: Command<
    (() => void) | undefined,
    [HTMLDivElement | null]
  >;
  readonly reloadDraft$: Command<void, []>;
  /** Advances each time this draft is marked for a fresh read. */
  readonly reloadVersion$: Computed<number>;
  /** Re-read this draft after provider edits or mail connector changes. */
  readonly subscribeChanges$: Command<void, [AbortSignal]>;
  readonly bounceAccess: ReturnType<typeof createGmailBounceAccess>;
  /** Shared across single cards, batch rows and their panels. */
  readonly approval$: Computed<GmailReview | null>;
  readonly outcome$: Computed<MailDraftOutcome | null>;
  readonly ready$: Computed<Promise<boolean>>;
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
  readonly delete$: Command<
    Promise<boolean>,
    [string | undefined, AbortSignal]
  >;
  readonly readGmail$: Command<Promise<void>, [AbortSignal]>;
  readonly send$: Command<Promise<void>, [string | undefined, AbortSignal]>;
}

export type MailDraftCardSignalsRegistry = CardSignalsRegistry<
  MailDraftDescriptor,
  MailDraftSignals
>;

export const deleteStandaloneMailDraft$: Command<
  Promise<void>,
  [MailDraftSignals, string | undefined, AbortSignal]
> = command(
  async (
    { set },
    draft: MailDraftSignals,
    reviewedMessageId: string | undefined,
    signal: AbortSignal,
  ) => {
    await set(draft.delete$, reviewedMessageId, signal);
  },
);

function createAttachmentPreviews(
  descriptor: MailDraftDescriptor,
  draft$: Computed<Promise<MailDraft | null>>,
): Pick<MailDraftSignals, "attachmentPreviews$" | "setAttachmentScopeRef$"> {
  const attachmentObjectUrls = new Map<string, string>();
  const attachmentScopeActive$ = state(false);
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
      if (!get(attachmentScopeActive$)) {
        return { attachments: [], inlineImages: [] };
      }
      const currentLoadVersion = ++loadVersion;
      const draftPromise = get(draft$);
      const client = get(apiClient$)(mailContract);
      const draft = await draftPromise;
      if (currentLoadVersion !== loadVersion || draft?.gmailReview) {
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
          const response = await accept(
            client.getAttachment({
              params: {
                mailDraftId: descriptor.mailDraftId,
                partId,
              },
              // A replacement Gmail message can reuse the previous MIME part ID.
              fetchOptions: {
                cache:
                  draft?.provider === "gmail" &&
                  (draft.status === "draft" || draft.status === "queued")
                    ? "no-cache"
                    : "default",
              },
            }),
            [200, 404],
          );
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
  const setAttachmentScopeRef$ = onRef(
    command(({ set }, _element: HTMLDivElement, signal: AbortSignal) => {
      set(attachmentScopeActive$, true);
      signal.addEventListener(
        "abort",
        () => {
          releaseAttachmentObjectUrls();
          set(attachmentScopeActive$, false);
        },
        { once: true },
      );
    }),
  );
  return {
    attachmentPreviews$,
    setAttachmentScopeRef$,
  };
}

export function isMailDraftReady(draft: MailReviewDraft | null): boolean {
  return (
    draft !== null &&
    draft.status === "draft" &&
    draft.detailAvailable &&
    draft.accessStatus !== "reconnect" &&
    draft.to.length + draft.cc.length + draft.bcc.length > 0
  );
}

function canMutateDraft(
  draft: MailDraft | null,
  action: "send" | "delete",
): boolean {
  return (
    draft !== null &&
    draft.status === "draft" &&
    draft.detailAvailable &&
    draft.accessStatus !== "reconnect" &&
    (action !== "send" || isMailDraftReady(draft))
  );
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

interface MailDraftMutationContext {
  readonly descriptor: MailDraftDescriptor;
  readonly draft$: Computed<Promise<MailDraft | null>>;
  readonly outcome$: ReturnType<typeof state<MailDraftOutcome | null>>;
  readonly reloadDraft$: Command<void, []>;
  readonly reviewed: ReturnType<typeof createGmailReview>;
}

function createPerformMutationCommand(
  context: MailDraftMutationContext,
  clearInFlight: () => void,
) {
  const { draft$, outcome$, reloadDraft$, reviewed } = context;

  const commitWriteResult$ = command(
    (
      { set },
      action: "send" | "delete",
      write: PromiseSettledResult<
        | { readonly status: 204 }
        | { readonly status: "declined" }
        | {
            readonly status: 200;
            readonly body: { readonly mailDraft: MailDraft };
          }
      >,
    ): MailDraftMutationResult => {
      if (write.status === "rejected") {
        const error: unknown = write.reason;
        const classified = classifyMutationRejection(action, error);
        if (
          classified.outcome === "unknown" ||
          classified.outcome === "failed"
        ) {
          set(outcome$, classified.outcome);
        }
        if (classified.reload) {
          set(reloadDraft$);
        }
        return { action, outcome: classified.outcome, error };
      }
      if (write.value.status === "declined") {
        return { action, outcome: "skipped" };
      }
      if (
        write.value.status === 204 ||
        (action === "delete" &&
          write.value.body.mailDraft.gmailReview === "trashed")
      ) {
        set(outcome$, "deleted");
        set(reloadDraft$);
        return { action, outcome: "deleted" };
      }
      const updated = write.value.body.mailDraft;
      if (updated.status === "sent") {
        set(outcome$, null);
        set(reloadDraft$);
        return { action, outcome: "sent" };
      }
      if (updated.status === "queued") {
        set(outcome$, "queued");
        return { action, outcome: "queued" };
      }
      set(outcome$, "unknown");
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
      const { action, canProceed } = request;
      const [read] = await Promise.allSettled([get(draft$)]);
      if (signal.aborted) {
        clearInFlight();
        signal.throwIfAborted();
      }
      if (canProceed && !canProceed()) {
        clearInFlight();
        return { action, outcome: "not_started" };
      }
      if (read.status === "rejected") {
        clearInFlight();
        const outcome =
          action === "send" && isMailRateLimitedError(read.reason)
            ? "rate_limited"
            : "failed";
        return { action, outcome, error: read.reason };
      }
      if (
        !read.value ||
        !canMutateDraft(read.value, action) ||
        request.reviewedMessageId !== gmailReviewId(read.value)
      ) {
        clearInFlight();
        return { action, outcome: "skipped" };
      }
      // Retirement cannot prove that an already-dispatched write did not run.
      const markInterrupted = () => {
        clearInFlight();
        set(outcome$, "unknown");
      };
      signal.addEventListener("abort", markInterrupted, { once: true });
      const [write] = await Promise.allSettled([
        set(reviewed.write$, action, read.value, signal),
      ]);
      signal.throwIfAborted();
      signal.removeEventListener("abort", markInterrupted);
      clearInFlight();
      const result = set(commitWriteResult$, action, write);
      signal.throwIfAborted();
      return result;
    },
  );
}

function createBatchItemCommands(
  context: MailDraftMutationContext,
  lock: {
    readonly acquire: () => boolean;
    readonly release: () => void;
  },
) {
  const { outcome$, reloadDraft$ } = context;

  const beginBatchSend$ = command(({ get, set }): boolean => {
    const currentOutcome = get(outcome$);
    if (isLockedOutcome(currentOutcome) || !lock.acquire()) {
      return false;
    }
    if (currentOutcome === "failed") {
      set(outcome$, null);
    }
    return true;
  });

  const applyBatchSendItem$ = command(
    ({ set }, item: SendMailDraftBatchItem): MailDraftMutationResult => {
      lock.release();
      if (item.outcome === "sent") {
        set(outcome$, null);
        set(reloadDraft$);
        return { action: "send", outcome: "sent" };
      }
      if (item.outcome === "deleted") {
        set(outcome$, "deleted");
        set(reloadDraft$);
        return { action: "send", outcome: "deleted" };
      }
      if (item.outcome === "queued") {
        set(outcome$, "queued");
        return { action: "send", outcome: "queued" };
      }
      if (item.outcome === "sending") {
        set(outcome$, "unknown");
        set(reloadDraft$);
        return { action: "send", outcome: "unknown" };
      }
      if (item.outcome === "failed") {
        set(outcome$, "failed");
      }
      return {
        action: "send",
        outcome: item.outcome,
        ...(item.message ? { error: new Error(item.message) } : {}),
      };
    },
  );

  const markBatchSendInterrupted$ = command(({ set }) => {
    lock.release();
    set(outcome$, "unknown");
  });

  return {
    beginBatchSend$,
    applyBatchSendItem$,
    markBatchSendInterrupted$,
  };
}

function createMailDraftMutations(context: MailDraftMutationContext) {
  const { draft$, outcome$ } = context;
  let inFlight = false;
  const lock = {
    acquire: () => {
      if (inFlight) {
        return false;
      }
      inFlight = true;
      return true;
    },
    release: () => {
      inFlight = false;
    },
  };

  const ready$ = computed(async (get) => {
    if (isLockedOutcome(get(outcome$))) {
      return false;
    }
    return isMailDraftReady(await get(draft$));
  });

  const perform$ = createPerformMutationCommand(context, lock.release);
  const mutate$ = command(
    (
      { get, set },
      request: MailDraftMutationRequest,
      signal: AbortSignal,
    ): Promise<MailDraftMutationResult> => {
      signal.throwIfAborted();
      const { action, canProceed } = request;
      if (canProceed && !canProceed()) {
        return Promise.resolve({ action, outcome: "not_started" });
      }
      const currentOutcome = get(outcome$);
      if (isLockedOutcome(currentOutcome) || !lock.acquire()) {
        return Promise.resolve({ action, outcome: "skipped" });
      }
      if (currentOutcome === "failed") {
        set(outcome$, null);
      }
      return set(perform$, request, signal);
    },
  );

  const delete$ = command(
    async (
      { set },
      reviewedMessageId: string | undefined,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const result = await set(
        mutate$,
        { action: "delete", reviewedMessageId },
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
      reviewedMessageId: string | undefined,
      signal: AbortSignal,
    ): Promise<void> => {
      const result = await set(
        mutate$,
        { action: "send", reviewedMessageId },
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
    ready$,
    mutate$,
    ...createBatchItemCommands(context, lock),
    delete$,
    send$,
  };
}

export function createMailDraftSignals(
  descriptor: MailDraftDescriptor,
  threadId?: string,
  limitReads: LimitFunction = pLimit(MAX_CONCURRENT_DRAFT_READS),
): MailDraftSignals {
  const draftReloadVersion$ = state(0);
  const outcome$ = state<MailDraftOutcome | null>(null);
  const reviewed = createGmailReview(descriptor.mailDraftId);
  const approvedRead$ = state<MailDraft | null>(null);

  const draft$ = computed(async (get): Promise<MailDraft | null> => {
    get(draftReloadVersion$);
    const approved = get(approvedRead$);
    if (approved) {
      return approved;
    }
    const client = get(apiClient$)(mailContract);
    return await limitReads(async () => {
      const response = await accept(
        client.getDraft({
          params: { mailDraftId: descriptor.mailDraftId },
        }),
        [200, 404],
        undefined,
        {
          expectedErrors: { 409: [GMAIL_DRAFT_READ_TIMEOUT_CODE] },
          showExpectedErrorToast: false,
        },
      );
      return response.status === 200 ? response.body.mailDraft : null;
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
    if (result.status === 200 && version === get(draftReloadVersion$)) {
      set(approvedRead$, result.body.mailDraft);
      set(draftReloadVersion$, version + 1);
    }
  });

  const reloadDraft$ = command(({ get, set }) => {
    set(approvedRead$, null);
    // Preserve uncertain-send lock ("unknown"), local discard ("deleted"),
    // and last failed outcome ("failed") across readbacks; clear "queued" so
    // Ably `mailDraftChanged` reflects the server's delivered status.
    if (get(outcome$) === "queued") {
      set(outcome$, null);
    }
    set(draftReloadVersion$, (version) => {
      return version + 1;
    });
  });

  const reloadOnConnectorChange$ = command(
    ({ set }, payload: unknown): boolean => {
      if (isMailConnectorChange(payload)) {
        set(reloadDraft$);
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
    outcome$,
    reloadDraft$,
    reviewed,
  });
  const attachmentPreviews = createAttachmentPreviews(descriptor, draft$);

  return {
    mailDraftId: descriptor.mailDraftId,
    originalUrl: descriptor.originalUrl,
    href: descriptor.href,
    threadId,
    draft$,
    bounceAccess: createGmailBounceAccess(
      descriptor.mailDraftId,
      draft$,
      limitReads,
    ),
    ...attachmentPreviews,
    reloadDraft$,
    reloadVersion$: computed((get) => {
      return get(draftReloadVersion$);
    }),
    subscribeChanges$,
    approval$: reviewed.approval$,
    readGmail$,
    outcome$: computed((get) => {
      return get(outcome$);
    }),
    ...mutations,
  };
}

export function createMailDraftCardSignalsRegistry(
  threadId?: string,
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
        set(signals.reloadDraft$);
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

  return createCardSignalsRegistry(
    (descriptor: MailDraftDescriptor) => {
      return descriptor.mailDraftId.toLowerCase();
    },
    (descriptor) => {
      const signals = createMailDraftSignals(descriptor, threadId, limitReads);
      byId.set(signals.mailDraftId, signals);
      return signals;
    },
    subscribeAll$,
  );
}
