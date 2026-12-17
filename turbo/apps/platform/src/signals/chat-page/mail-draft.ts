import { createReviewedSend, type GmailReview } from "./gmail-reviewed-send.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import pLimit, { type LimitFunction } from "p-limit";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  MailAttachment,
  MailDraft,
  MailDraftBatchMember,
  MailDraftStatus,
  MailInlineImage,
  SendMailDraftBatchItem,
} from "@okouai/api-contracts/contracts/mail";
import {
  MAIL_RATE_LIMITED_CODE,
  type MailReviewDraft,
} from "@okouai/api-contracts/validators/mail";
import { mailDraftChangedEvent } from "@okouai/api-contracts/validators/realtime";

import type { MailReviewReader } from "./mail-draft-review.ts";
import { accept } from "../../lib/accept.ts";
import { ApiError } from "../../lib/api-error.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { onRef } from "../utils.ts";
import {
  createTextPreviewComputedFromBlob,
  type TextPreviewComputed,
} from "../text-preview.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";
import { isConnectorChangedPayloadFor } from "../connector-change.ts";
import { setAblyInvalidationLoop$, setAblyPayloadLoop$ } from "../realtime.ts";

const MAX_CONCURRENT_DRAFT_READS = 8;
interface MailDraftSummary extends Pick<
  MailDraftBatchMember,
  "provider" | "status"
> {
  readonly ready: boolean;
}

export interface MailDraftDescriptor {
  readonly mailDraftId: string;
  readonly originalUrl: string;
  readonly href: string;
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

/** The connectors a mail draft can be waiting for. */
const MAIL_CONNECTOR_SLUGS = ["gmail", "outlook-mail"] as const;

export type MailDraftAttempt = "idle" | "sending" | "deleting" | "unknown";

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

function isMailRateLimitedError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.code === MAIL_RATE_LIMITED_CODE &&
    (error.status === 400 || error.status === 409 || error.status === 429)
  );
}

type MailDraftMutationRequest =
  | "send"
  | "delete"
  | {
      readonly action: "send" | "delete";
      readonly canProceed: () => boolean;
    };

export interface MailDraftSignals extends MailDraftDescriptor {
  /** Present only when the mail is displayed inside a chat. */
  readonly threadId: string | undefined;
  readonly createReview: (
    reader$: Computed<MailReviewReader>,
  ) => Computed<Promise<MailReviewDraft | null>>;
  readonly draft$: Computed<Promise<MailDraft | null>>;
  readonly sidebarDraft$: Computed<Promise<MailDraft | null>>;
  readonly attachmentPreviews$: Computed<Promise<MailAttachmentPreviews>>;
  readonly setAttachmentScopeRef$: Command<
    (() => void) | undefined,
    [HTMLDivElement | null]
  >;
  readonly reloadDraft$: Command<void, []>;
  /** A confirmed local write, null after discard and undefined before a write. */
  readonly writtenDraft$: Computed<MailDraft | null | undefined>;
  /** The latest provider read or local write, available without fetching. */
  readonly knownSummary$: Computed<MailDraftSummary | undefined>;
  /** Advances each time this draft is marked for a fresh read. */
  readonly reloadVersion$: Computed<number>;
  /** Re-read this draft after provider edits or mail connector changes. */
  readonly subscribeChanges$: Command<void, [AbortSignal]>;
  /** Shared across single cards, batch rows and their panels. */
  readonly approval$: Computed<GmailReview | null>;
  readonly attempt$: Computed<MailDraftAttempt>;
  readonly ready$: Computed<Promise<boolean>>;
  readonly mutation$: Computed<Promise<MailDraftMutationResult> | null>;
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
  readonly delete$: Command<Promise<void>, [AbortSignal]>;
  readonly send$: Command<Promise<MailDraftStatus>, [AbortSignal]>;
}

export type MailDraftCardSignalsRegistry = CardSignalsRegistry<
  MailDraftDescriptor,
  MailDraftSignals
>;

export function parseMailDraftUrl({
  url,
  value,
}: TrustedPlatformLink): MailDraftDescriptor | null {
  const match = url.pathname.match(
    /^\/mail\/drafts\/([0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})\/?$/iu,
  );
  const mailDraftId = match?.[1];
  if (!mailDraftId) {
    return null;
  }
  return {
    mailDraftId: mailDraftId.toLowerCase(),
    originalUrl: value,
    href: `/mail/drafts/${mailDraftId}`,
  };
}

function createAttachmentPreviews(
  descriptor: MailDraftDescriptor,
  sidebarDraft$: Computed<Promise<MailDraft | null>>,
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
      const draftPromise = get(sidebarDraft$);
      const client = get(apiClient$)(mailContract);
      const draft = await draftPromise;
      if (currentLoadVersion !== loadVersion) {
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

interface MailDraftResourceSignals extends Pick<
  MailDraftSignals,
  | "createReview"
  | "draft$"
  | "sidebarDraft$"
  | "reloadDraft$"
  | "knownSummary$"
  | "reloadVersion$"
  | "subscribeChanges$"
> {
  readonly draftOverride$: State<MailDraft | null | undefined>;
  readonly reviewed: ReturnType<typeof createReviewedSend>;
  readonly attempt$: State<MailDraftAttempt>;
  readonly reloadDeferred$: State<boolean>;
  readonly mutation$: State<Promise<MailDraftMutationResult> | null>;
  readonly clearQueuedMutationOnReload$: State<boolean>;
}

function summarizeMailDraft(
  draft: MailReviewDraft | null,
  missingStatus: MailDraftSummary["status"],
): MailDraftSummary {
  return {
    provider: draft?.provider ?? null,
    status: draft?.status ?? missingStatus,
    ready: isMailDraftReady(draft),
  };
}

function createMailDraftReads(
  descriptor: MailDraftDescriptor,
  limitReads: LimitFunction,
) {
  const draftOverride$ = state<MailDraft | null | undefined>(undefined);
  const readSummary$ = state<MailDraftSummary | undefined>(undefined);
  const draftReloadVersion$ = state(0);
  const readRemote$ = state<
    ((client: ApiClientFactory) => Promise<MailDraft | null>) | null
  >(null);
  const draft$ = computed(async (get): Promise<MailDraft | null> => {
    get(draftReloadVersion$);
    const override = get(draftOverride$);
    if (override !== undefined) {
      return override;
    }
    const read = get(readRemote$);
    if (!read) {
      throw new Error("Mail draft read owner is not initialized");
    }
    return await read(get(apiClient$));
  });
  // Opening an email loads its body. That newer provider read takes
  // precedence over an in-flight header until the next invalidation.
  const detail$ = state<MailDraft | null | undefined>(undefined);
  const readReview$ = state<
    ((reader: MailReviewReader) => Promise<MailReviewDraft | null>) | null
  >(null);
  const createReview = (reader$: Computed<MailReviewReader>) => {
    return computed(async (get) => {
      const version = get(draftReloadVersion$);
      const written = get(draftOverride$);
      if (written !== undefined) {
        return written;
      }
      const detail = get(detail$);
      if (detail !== undefined) {
        return detail;
      }
      // A later provider event invalidates just this draft, not the batch.
      const reader = get(reader$);
      if (version !== (reader.versions.get(descriptor.mailDraftId) ?? 0)) {
        return await get(draft$);
      }
      const read = get(readReview$);
      if (!read) {
        throw new Error("Mail draft read owner is not initialized");
      }
      return await read(reader);
    });
  };
  const subscribeReads$ = command(({ get, set }, signal: AbortSignal) => {
    // Registration owns both realtime updates and all reads for this card.
    const read = (client: ApiClientFactory) => {
      const version = get(draftReloadVersion$);
      return limitReads(async () => {
        signal.throwIfAborted();
        const response = await accept(
          client(mailContract).getDraft({
            params: { mailDraftId: descriptor.mailDraftId },
            fetchOptions: { signal },
          }),
          [200, 404],
          signal,
        );
        const draft = response.status === 200 ? response.body.mailDraft : null;
        if (version === get(draftReloadVersion$)) {
          set(detail$, draft);
          set(readSummary$, summarizeMailDraft(draft, null));
        }
        return draft;
      });
    };
    const readReview = async (reader: MailReviewReader) => {
      const version = get(draftReloadVersion$);
      const draft = await reader.read(descriptor.mailDraftId);
      signal.throwIfAborted();
      if (version === get(draftReloadVersion$) && get(detail$) === undefined) {
        set(readSummary$, summarizeMailDraft(draft, null));
      }
      return draft;
    };
    set(readReview$, () => {
      return readReview;
    });
    set(readRemote$, () => {
      return read;
    });
  });
  return {
    draftOverride$,
    readSummary$,
    draftReloadVersion$,
    detail$,
    draft$,
    createReview,
    subscribeReads$,
  };
}

function createMailDraftResourceSignals(
  descriptor: MailDraftDescriptor,
  limitReads: LimitFunction,
): MailDraftResourceSignals {
  const {
    draftOverride$,
    readSummary$,
    draftReloadVersion$,
    detail$,
    draft$,
    createReview,
    subscribeReads$,
  } = createMailDraftReads(descriptor, limitReads);
  const attempt$ = state<MailDraftAttempt>("idle");
  const reloadDeferred$ = state(false);
  const mutation$ = state<Promise<MailDraftMutationResult> | null>(null);
  const clearQueuedMutationOnReload$ = state(false);
  const sidebarDraft$ = draft$;
  const reloadDraft$ = command(({ get, set }) => {
    const attempt = get(attempt$);
    if (attempt === "sending" || attempt === "deleting") {
      // A provider invalidation arriving during a write is reconciled afterward.
      set(reloadDeferred$, true);
      return;
    }
    const override = get(draftOverride$);
    // A delayed provider read cannot undo this session's confirmed write.
    if (override === null || override?.status === "sent") {
      return;
    }
    set(draftOverride$, undefined);
    set(readSummary$, undefined);
    set(detail$, undefined);
    if (get(clearQueuedMutationOnReload$)) {
      set(clearQueuedMutationOnReload$, false);
      set(mutation$, null);
    }
    set(draftReloadVersion$, (version) => {
      return version + 1;
    });
  });
  const reloadOnConnectorChange$ = command(
    ({ set }, payload: unknown): boolean => {
      if (
        MAIL_CONNECTOR_SLUGS.some((connectorSlug) => {
          return isConnectorChangedPayloadFor(payload, connectorSlug);
        })
      ) {
        set(reloadDraft$);
      }
      return false;
    },
  );
  const subscribeChanges$ = command(({ set }, signal: AbortSignal) => {
    set(subscribeReads$, signal);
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
        topic: "connector:changed",
        loopCommand$: reloadOnConnectorChange$,
      },
      signal,
    );
  });
  return {
    draftOverride$,
    reviewed: createReviewedSend(descriptor.mailDraftId),
    attempt$,
    reloadDeferred$,
    mutation$,
    clearQueuedMutationOnReload$,
    draft$,
    createReview,
    sidebarDraft$,
    reloadDraft$,
    knownSummary$: computed((get) => {
      const written = get(draftOverride$);
      if (written === undefined) {
        return get(readSummary$);
      }
      return summarizeMailDraft(written, "deleted");
    }),
    reloadVersion$: computed((get) => {
      return get(draftReloadVersion$);
    }),
    subscribeChanges$,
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
  readonly attempt: MailDraftAttempt;
  readonly outcome: "rate_limited" | "failed" | "unknown";
  readonly reload: boolean;
} {
  if (action === "send" && isMailRateLimitedError(error)) {
    // Confirmed not accepted by the provider; keep retryable and skip
    // immediate GET reload to avoid amplifying rate limits.
    return { attempt: "idle", outcome: "rate_limited", reload: false };
  }
  const confirmedFailure =
    error instanceof ApiError && [400, 401, 403, 404].includes(error.status);
  return {
    attempt: confirmedFailure ? "idle" : "unknown",
    outcome: confirmedFailure ? "failed" : "unknown",
    reload: true,
  };
}

function unpackMutationRequest(request: MailDraftMutationRequest): {
  readonly action: "send" | "delete";
  readonly canProceed: (() => boolean) | undefined;
} {
  return typeof request === "string"
    ? { action: request, canProceed: undefined }
    : { action: request.action, canProceed: request.canProceed };
}

function createMailDraftMutationOperation(
  descriptor: MailDraftDescriptor,
  resources: MailDraftResourceSignals,
): MailDraftSignals["mutate$"] {
  const finish$ = command(({ get, set }, attempt: MailDraftAttempt) => {
    set(resources.attempt$, attempt);
    if (get(resources.reloadDeferred$)) {
      set(resources.reloadDeferred$, false);
      set(resources.reloadDraft$);
    }
  });
  const perform$ = command(
    async (
      { get, set },
      request: MailDraftMutationRequest,
      signal: AbortSignal,
    ): Promise<MailDraftMutationResult> => {
      const { action, canProceed } = unpackMutationRequest(request);
      const [read] = await Promise.allSettled([get(resources.draft$)]);
      if (signal.aborted) {
        set(finish$, "idle");
        signal.throwIfAborted();
      }
      if (canProceed && !canProceed()) {
        set(finish$, "idle");
        return { action, outcome: "not_started" };
      }
      if (read.status === "rejected") {
        set(finish$, "idle");
        const outcome =
          action === "send" && isMailRateLimitedError(read.reason)
            ? "rate_limited"
            : "failed";
        return { action, outcome, error: read.reason };
      }
      if (!canMutateDraft(read.value, action)) {
        set(finish$, "idle");
        return { action, outcome: "skipped" };
      }
      const client = get(apiClient$)(mailContract);
      const params = { mailDraftId: descriptor.mailDraftId };
      // Retirement cannot prove that an already-dispatched write did not run.
      const markInterrupted = () => {
        set(finish$, "unknown");
      };
      signal.addEventListener("abort", markInterrupted, { once: true });
      // Keep the original request and its structured rejection. A rejected
      // write is not evidence that the provider did not perform it.
      const [write] = await Promise.allSettled([
        action === "send"
          ? set(resources.reviewed.send$, read.value, signal)
          : accept(
              client.deleteDraft({ params, fetchOptions: { signal } }),
              [204],
              signal,
            ),
      ]);
      signal.throwIfAborted();
      signal.removeEventListener("abort", markInterrupted);
      if (write.status === "rejected") {
        const error: unknown = write.reason;
        const classified = classifyMutationRejection(action, error);
        set(finish$, classified.attempt);
        if (classified.reload) {
          set(resources.reloadDraft$);
        }
        signal.throwIfAborted();
        return { action, outcome: classified.outcome, error };
      }
      if (write.value.status === 204) {
        if (action === "send") {
          set(finish$, "idle");
          return { action, outcome: "skipped" };
        }
        set(resources.draftOverride$, null);
        set(finish$, "idle");
        signal.throwIfAborted();
        return { action, outcome: "deleted" };
      }
      const updated = write.value.body.mailDraft;
      set(resources.draftOverride$, updated);
      if (updated.status === "sent") {
        set(finish$, "idle");
        signal.throwIfAborted();
        return { action, outcome: "sent" };
      }
      if (updated.status === "queued") {
        set(finish$, "idle");
        signal.throwIfAborted();
        return { action, outcome: "queued" };
      }
      set(finish$, "unknown");
      signal.throwIfAborted();
      return { action, outcome: "unknown" };
    },
  );
  return perform$;
}

function createMailDraftBatchMutationCommands(
  resources: MailDraftResourceSignals,
): Pick<
  MailDraftSignals,
  "beginBatchSend$" | "applyBatchSendItem$" | "markBatchSendInterrupted$"
> {
  const { mutation$ } = resources;
  const finishBatch$ = command(({ get, set }, attempt: MailDraftAttempt) => {
    set(resources.attempt$, attempt);
    if (get(resources.reloadDeferred$)) {
      set(resources.reloadDeferred$, false);
      set(resources.reloadDraft$);
    }
  });
  const beginBatchSend$ = command(({ get, set }): boolean => {
    if (get(resources.attempt$) !== "idle") {
      return false;
    }
    set(resources.attempt$, "sending");
    return true;
  });
  const applyBatchSendItem$ = command(
    ({ set }, item: SendMailDraftBatchItem): MailDraftMutationResult => {
      if (item.outcome === "sent" || item.outcome === "deleted") {
        if (item.mailDraft) {
          set(resources.draftOverride$, item.mailDraft);
        }
        const result: MailDraftMutationResult = {
          action: "send",
          outcome: item.outcome,
        };
        set(mutation$, Promise.resolve(result));
        set(finishBatch$, "idle");
        return result;
      }
      if (item.outcome === "queued") {
        const result: MailDraftMutationResult = {
          action: "send",
          outcome: "queued",
        };
        set(resources.clearQueuedMutationOnReload$, true);
        set(mutation$, Promise.resolve(result));
        set(finishBatch$, "idle");
        return result;
      }
      if (item.outcome === "sending") {
        if (item.mailDraft) {
          set(resources.draftOverride$, item.mailDraft);
        }
        const result: MailDraftMutationResult = {
          action: "send",
          outcome: "unknown",
        };
        set(mutation$, Promise.resolve(result));
        set(finishBatch$, "unknown");
        return result;
      }
      const result: MailDraftMutationResult = {
        action: "send",
        outcome: item.outcome,
        ...(item.message ? { error: new Error(item.message) } : {}),
      };
      set(mutation$, Promise.resolve(result));
      set(finishBatch$, "idle");
      return result;
    },
  );
  const markBatchSendInterrupted$ = command(({ set }) => {
    const result: MailDraftMutationResult = {
      action: "send",
      outcome: "unknown",
    };
    set(mutation$, Promise.resolve(result));
    set(finishBatch$, "unknown");
  });
  return { beginBatchSend$, applyBatchSendItem$, markBatchSendInterrupted$ };
}

function createMailDraftMutationSignals(
  descriptor: MailDraftDescriptor,
  resources: MailDraftResourceSignals,
): Pick<
  MailDraftSignals,
  | "delete$"
  | "send$"
  | "mutate$"
  | "beginBatchSend$"
  | "applyBatchSendItem$"
  | "markBatchSendInterrupted$"
  | "mutation$"
  | "attempt$"
  | "approval$"
  | "ready$"
> {
  const { mutation$ } = resources;
  const batchCommands = createMailDraftBatchMutationCommands(resources);
  const ready$ = computed(async (get) => {
    const attempt = get(resources.attempt$);
    const draft = await get(resources.draft$);
    return attempt === "idle" && isMailDraftReady(draft);
  });
  const perform$ = createMailDraftMutationOperation(descriptor, resources);
  const mutate$ = command(
    (
      { get, set },
      request: MailDraftMutationRequest,
      signal: AbortSignal,
    ): Promise<MailDraftMutationResult> => {
      signal.throwIfAborted();
      const { action, canProceed } = unpackMutationRequest(request);
      if (canProceed && !canProceed()) {
        return Promise.resolve({ action, outcome: "not_started" });
      }
      if (get(resources.attempt$) !== "idle") {
        return Promise.resolve({ action, outcome: "skipped" });
      }
      // Acquire before the first await: all cards/panels for this ID share it.
      set(resources.attempt$, action === "send" ? "sending" : "deleting");
      const pending = set(perform$, request, signal);
      set(mutation$, pending);
      return pending;
    },
  );
  const delete$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      const result = await set(mutate$, "delete", signal);
      if (result.outcome !== "deleted") {
        throw result.error ?? new Error("The draft was not discarded");
      }
    },
  );
  const send$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<MailDraftStatus> => {
      const result = await set(mutate$, "send", signal);
      if (result.error) {
        throw result.error;
      }
      if (result.outcome === "sent") {
        return "sent";
      }
      if (result.outcome === "queued") {
        return "queued";
      }
      if (result.outcome === "unknown") {
        return "sending";
      }
      const draft = await get(resources.draft$);
      signal.throwIfAborted();
      return draft?.status ?? "deleted";
    },
  );
  return {
    delete$,
    send$,
    mutate$,
    ...batchCommands,
    approval$: resources.reviewed.approval$,
    mutation$: computed((get) => {
      return get(mutation$);
    }),
    attempt$: computed((get) => {
      return get(resources.attempt$);
    }),
    ready$,
  };
}

export function createMailDraftSignals(
  descriptor: MailDraftDescriptor,
  threadId?: string,
  limitReads = pLimit(MAX_CONCURRENT_DRAFT_READS),
): MailDraftSignals {
  const resources = createMailDraftResourceSignals(descriptor, limitReads);
  const mutations = createMailDraftMutationSignals(descriptor, resources);
  const attachmentPreviews = createAttachmentPreviews(
    descriptor,
    resources.sidebarDraft$,
  );
  return {
    mailDraftId: descriptor.mailDraftId,
    originalUrl: descriptor.originalUrl,
    href: descriptor.href,
    threadId,
    draft$: resources.draft$,
    createReview: resources.createReview,
    sidebarDraft$: resources.sidebarDraft$,
    ...attachmentPreviews,
    reloadDraft$: resources.reloadDraft$,
    writtenDraft$: computed((get) => {
      return get(resources.draftOverride$);
    }),
    knownSummary$: resources.knownSummary$,
    reloadVersion$: resources.reloadVersion$,
    subscribeChanges$: resources.subscribeChanges$,
    ...mutations,
  };
}

export function createMailDraftCardSignalsRegistry(
  threadId?: string,
): MailDraftCardSignalsRegistry {
  // All cards in a review share a mailbox read budget, including off-page drafts.
  const limitReads = pLimit(MAX_CONCURRENT_DRAFT_READS);
  return createCardSignalsRegistry(
    (descriptor: MailDraftDescriptor) => {
      return descriptor.mailDraftId.toLowerCase();
    },
    (descriptor) => {
      return createMailDraftSignals(descriptor, threadId, limitReads);
    },
    (signals) => {
      return signals.subscribeChanges$;
    },
  );
}
