import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import { and, desc, eq, sql } from "drizzle-orm";
import { db$ } from "../external/db";
import { env } from "../../lib/env";
import { command } from "ccstate";
import {
  mailDraftBatchGetIosTransforms,
  mailDraftGetIosTransforms,
  mailDraftSendIosTransforms,
} from "@okouai/api-contracts/client-transforms/mail-draft-queued";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import {
  GMAIL_DRAFT_READ_TIMEOUT_CODE,
  MAIL_RATE_LIMITED_CODE,
  MAIL_SEND_TEMPORARILY_REJECTED_CODE,
} from "@okouai/api-contracts/validators/mail";
import {
  MAIL_DRAFT_BATCH_TITLE_LIMIT,
  mailDraftBatchSchema,
} from "@okouai/core/mail-draft-batch";

import {
  badRequestMessage,
  conflict,
  httpError,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { createChatAction$ } from "../services/chat-actions";
import { mapConcurrent } from "../../lib/map-concurrent";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  createMailDraftBatch$,
  deleteMailDraft$,
  getMailDraftAttachment$,
  previewGmailAttachments$,
  loadOwnedMailDraftBatch$,
  mailDraftBatchSummary,
  getMailDraft$,
  gmailBounceAccess$,
  linkMailDraft$,
  listThreadMail$,
  sendMailDraft$,
  sendReviewedMailDraft$,
  sendMailDrafts$,
  reviewMailDraftMember$,
  reviewGmailDraft$,
  type MailDraftAttachmentSuccess,
  type MailDraftLinkMutationResult,
  type MailDraftMutationResult,
  type MailDraftRateLimitedResult,
} from "../services/mail-draft.service";

import { gmailReviewPolicy$ } from "../services/gmail-reviewed-send.service";

const listThreadMailParams$ = pathParamsOf(mailContract.listThreadMail);
const listThreadMailInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const mails = await set(
      listThreadMail$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        ...get(listThreadMailParams$),
      },
      signal,
    );
    return mails === null
      ? notFound("Chat thread not found")
      : { status: 200 as const, body: { mails } };
  },
);

// Reads may expose an existing review. Historical drafts without a request
// link back to the workspace and never manufacture a replacement.
const mutationResponse$ = command(
  async ({ get }, result: MailDraftMutationResult) => {
    const owner = get(organizationAuthContext$);
    switch (result.kind) {
      case "ok": {
        const [request] = await get(db$)
          .select({ id: chatActionRequests.id })
          .from(chatActionRequests)
          .where(
            and(
              eq(chatActionRequests.orgId, owner.orgId),
              eq(chatActionRequests.userId, owner.userId),
              eq(chatActionRequests.actionType, "email.review"),
              sql`${chatActionRequests.arguments}->>'draftId'=${result.mailDraftId}`,
            ),
          )
          .orderBy(desc(chatActionRequests.createdAt))
          .limit(1);
        return {
          status: 200 as const,
          body: {
            mailDraftId: result.mailDraftId,
            mailDraftUrl: new URL(
              request ? "/actions/" + request.id : "/",
              env("APP_URL"),
            ).href,
            mailDraft: result.mailDraft,
          },
        };
      }
      case "not_found": {
        return notFound(result.message);
      }
      case "conflict": {
        return conflict(result.message);
      }
    }
  },
);

function linkMutationResponse(
  result: MailDraftLinkMutationResult,
  reviewUrl: string | undefined,
) {
  switch (result.kind) {
    case "ok": {
      if (!reviewUrl) {
        return conflict("Email review unavailable");
      }
      return {
        status: 200 as const,
        body: {
          mailDraftId: result.mailDraftId,
          mailDraftUrl: reviewUrl,
        },
      };
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
}

const linkDraftBody$ = bodyResultOf(mailContract.linkDraft);
const linkDraftInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (env("CHAT_ACTIONS_ENABLED") !== "true") {
    return conflict("Email review unavailable");
  }
  const bodyResult = await get(linkDraftBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const input = bodyResult.data;
  const provider = input.provider ?? "gmail";
  const draftId =
    input.provider === "outlook"
      ? input.outlookMessageId
      : "draftId" in input
        ? input.draftId
        : input.gmailDraftId;
  if (provider === "gmail" && /\s/u.test(draftId)) {
    return badRequestMessage(
      "Invalid Gmail draft ID. Pass only the top-level id returned by Gmail when creating the draft.",
    );
  }
  const result = await set(
    linkMailDraft$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      threadId: input.threadId,
      provider,
      draftId,
      connectionId: "connectionId" in input ? input.connectionId : undefined,
      ...(auth.tokenType === "agent" ? { runId: auth.runId } : {}),
    },
    signal,
  );
  if (result.kind !== "ok") {
    return linkMutationResponse(result, undefined);
  }
  const action = await set(
    createChatAction$,
    {
      schemaVersion: 1,
      resumePrompt: input.resumePrompt,
      request: {
        actionType: "email.review",
        arguments: { draftId: result.mailDraftId },
      },
    },
    signal,
  );
  if (!action) {
    return conflict("Cannot create email review");
  }
  return linkMutationResponse(result, action.url);
});

const mailRateLimitedResponse$ = command(
  ({ set }, status: 400 | 409, result: MailDraftRateLimitedResult) => {
    if (result.retryAfterSeconds !== undefined) {
      set(setResHeader$, "Retry-After", String(result.retryAfterSeconds));
    }
    set(setResHeader$, "Cache-Control", "no-store");
    return {
      status,
      body: {
        error: {
          code: MAIL_RATE_LIMITED_CODE,
          message: result.message,
        },
      },
    };
  },
);

const createBatchBody$ = bodyResultOf(mailContract.createBatch);
const createBatchInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (env("CHAT_ACTIONS_ENABLED") !== "true") {
    return conflict("Email review unavailable");
  }
  const bodyResult = await get(createBatchBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const { threadId, ...input } = bodyResult.data;
  const batch = mailDraftBatchSchema.safeParse(input);
  if (!batch.success) {
    return badRequestMessage(
      `Supply at least one draft ID and a title of 1–${MAIL_DRAFT_BATCH_TITLE_LIMIT} characters.`,
    );
  }
  const result = await set(
    createMailDraftBatch$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      threadId,
      ...batch.data,
      ...(auth.tokenType === "agent" ? { runId: auth.runId } : {}),
    },
    signal,
  );
  if (result.kind === "not_found") {
    return notFound(result.message);
  }
  const action = await set(
    createChatAction$,
    {
      schemaVersion: 1,
      request: {
        actionType: "email.review",
        arguments: { batchId: result.batchId },
      },
    },
    signal,
  );
  if (!action) {
    return conflict("Cannot create email review");
  }
  return {
    status: 200 as const,
    body: {
      batchId: result.batchId,
      batchUrl: action.url,
    },
  };
});

const getBatchParams$ = pathParamsOf(mailContract.getBatch);
const getBatchInner$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const batch = await set(loadOwnedMailDraftBatch$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(getBatchParams$),
  });
  return batch === null
    ? notFound("Mail draft batch not found")
    : { status: 200 as const, body: mailDraftBatchSummary(batch) };
});

const reviewBatchParams$ = pathParamsOf(mailContract.reviewBatch);
const reviewBatchInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const batch = await set(loadOwnedMailDraftBatch$, {
    orgId,
    userId,
    ...get(reviewBatchParams$),
  });
  signal.throwIfAborted();
  if (!batch) {
    return notFound("Mail draft batch not found");
  }
  const gmailMcp =
    [...batch.members.values()].some((row) => {
      return row.provider === "gmail";
    }) && (await set(gmailReviewPolicy$, { orgId, userId }, signal)).reviewed;
  const cancelled = new AbortController();
  const owner = AbortSignal.any([
    signal,
    get(request$).raw.signal,
    cancelled.signal,
  ]);
  const encoder = new TextEncoder();
  const stream = new ReadableStream<Uint8Array>({
    async start(controller) {
      await mapConcurrent(batch.mailDraftIds, 8, async (mailDraftId) => {
        owner.throwIfAborted();
        const item = await set(
          reviewMailDraftMember$,
          { orgId, userId, batch, mailDraftId, gmailMcp },
          owner,
        );
        owner.throwIfAborted();
        controller.enqueue(encoder.encode(JSON.stringify(item) + "\n"));
      });
      owner.throwIfAborted();
      controller.close();
    },
    cancel() {
      cancelled.abort();
    },
  });
  return new Response(stream, {
    headers: {
      "Content-Type": "application/x-ndjson",
      "Cache-Control": "private, no-store, no-transform",
      "X-Accel-Buffering": "no",
    },
  });
});

const getDraftParams$ = pathParamsOf(mailContract.getDraft);
const getDraftInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(
    getMailDraft$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(getDraftParams$),
    },
    signal,
  );
  if (result.kind === "gmail_read_timeout") {
    return {
      status: 409 as const,
      body: {
        error: {
          code: GMAIL_DRAFT_READ_TIMEOUT_CODE,
          message: "Gmail took too long to respond.",
        },
      },
    };
  }
  return result.kind === "rate_limited"
    ? set(mailRateLimitedResponse$, 409, result)
    : set(mutationResponse$, result);
});

const getAttachmentParams$ = pathParamsOf(mailContract.getAttachment);

function attachmentResponseContentType(contentType: string): string {
  const mediaType = contentType.split(";", 1)[0]?.trim().toLowerCase();
  if (
    mediaType?.startsWith("text/") ||
    mediaType === "application/json" ||
    mediaType?.endsWith("+json")
  ) {
    return "application/octet-stream";
  }
  return contentType;
}

function attachmentResponse(
  result: MailDraftAttachmentSuccess,
  cacheControl: string,
) {
  const headers = new Headers();
  headers.set(
    "Content-Type",
    attachmentResponseContentType(result.contentType),
  );
  headers.set("Content-Length", String(result.content.byteLength));
  headers.set("Cache-Control", cacheControl);
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set(
    "Content-Disposition",
    `attachment; filename*=UTF-8''${encodeURIComponent(result.filename)}`,
  );
  const body = new Uint8Array(result.content.byteLength);
  body.set(result.content);
  return new Response(body, { status: 200, headers });
}

function reviewedAttachment(
  route:
    | typeof mailContract.listReviewedGmailAttachments
    | typeof mailContract.getReviewedGmailAttachment,
) {
  const params$ = pathParamsOf(route);
  const body$ = bodyResultOf(route);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    const result = await set(
      previewGmailAttachments$,
      {
        orgId,
        userId,
        ...get(params$),
        ...body.data,
      },
      signal,
    );
    switch (result.kind) {
      case "connect": {
        const response = conflict(
          "Connect Gmail for this mailbox to view attachments",
        );
        return {
          status: response.status,
          body: {
            ...response.body,
            connection: { email: result.email, account: result.account },
          },
        };
      }
      case "unavailable": {
        return notFound("Gmail attachment unavailable");
      }
      case "failed": {
        return providerUnavailable("Could not load Gmail attachments");
      }
      case "list": {
        return {
          status: 200 as const,
          body: { attachments: result.attachments },
        };
      }
      case "ok": {
        return attachmentResponse(result, "private, no-store");
      }
    }
  });
}

const getAttachmentInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const result = await set(
      getMailDraftAttachment$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        ...get(getAttachmentParams$),
      },
      signal,
    );
    switch (result.kind) {
      case "not_found": {
        return notFound(result.message);
      }
      case "conflict": {
        return conflict(result.message);
      }
      case "ok": {
        return attachmentResponse(result, "private, max-age=300");
      }
    }
  },
);

const deleteDraftParams$ = pathParamsOf(mailContract.deleteDraft);
const deleteDraftInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(
    deleteMailDraft$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(deleteDraftParams$),
    },
    signal,
  );
  if (result.kind !== "ok") {
    return set(mutationResponse$, result);
  }
  return { status: 204 as const, body: undefined };
});

function reviewedAction(action: "send" | "trash" | "read") {
  const route =
    action === "send"
      ? mailContract.sendReviewedDraft
      : action === "trash"
        ? mailContract.trashReviewedDraft
        : mailContract.readReviewedDraft;
  const reviewedParams$ = pathParamsOf(route);
  const reviewedBody$ = bodyResultOf(route);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const review = await get(reviewedBody$);
    signal.throwIfAborted();
    if (!review.ok) {
      return review.response;
    }
    const args = {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(reviewedParams$),
      review: review.data,
    };
    const result =
      action === "send"
        ? await set(sendReviewedMailDraft$, args, signal)
        : await set(reviewGmailDraft$, { ...args, action }, signal);
    if (result.kind === "declined") {
      return { status: 204 as const, body: undefined };
    }
    if (result.kind === "approval") {
      return { status: 202 as const, body: result.approval };
    }
    if (result.kind === "blocked") {
      if (action === "trash" && "code" in result && result.code) {
        return httpError(400, result.code, result.message);
      }
      return badRequestMessage(result.message);
    }
    return set(mutationResponse$, result);
  });
}

const sendDraftParams$ = pathParamsOf(mailContract.sendDraft);
const sendDraftInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const result = await set(
    sendMailDraft$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...get(sendDraftParams$),
    },
    signal,
  );
  if (result.kind === "rate_limited") {
    return set(mailRateLimitedResponse$, 400, result);
  }
  if (result.kind === "temporarily_rejected") {
    // 400 is a confirmed non-send for every client, so the draft stays retryable.
    return {
      status: 400 as const,
      body: {
        error: {
          code: MAIL_SEND_TEMPORARILY_REJECTED_CODE,
          message: result.message,
        },
      },
    };
  }
  return result.kind === "rejected"
    ? badRequestMessage(result.message)
    : set(mutationResponse$, result);
});

const bounceParams$ = pathParamsOf(mailContract.gmailBounceAccess);
const bounceBody$ = bodyResultOf(mailContract.gmailBounceAccess);
const gmailBounceAccessInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(bounceBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const access = await set(
      gmailBounceAccess$,
      { orgId, userId, ...get(bounceParams$), ...body.data },
      signal,
    );
    signal.throwIfAborted();
    return access
      ? { status: 200 as const, body: access }
      : notFound("Gmail bounce check unavailable");
  },
);

const sendDraftsBody$ = bodyResultOf(mailContract.sendDrafts);
const sendDraftsInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(sendDraftsBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const results = await set(
    sendMailDrafts$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      mailDraftIds: bodyResult.data.mailDraftIds,
    },
    signal,
  );
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { results: [...results] },
  };
});

const mailDraftLinkAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  agentAccess: true as const,
  accept: Object.freeze(["session", "agent"] as const),
});

const mailDraftHumanAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  accept: Object.freeze(["session"] as const),
});

export const mailRoutes: readonly RouteEntry[] = [
  {
    route: mailContract.listThreadMail,
    handler: authRoute(mailDraftHumanAuth, listThreadMailInner$),
  },
  {
    route: mailContract.linkDraft,
    handler: authRoute(mailDraftLinkAuth, linkDraftInner$),
  },
  {
    route: mailContract.gmailBounceAccess,
    handler: authRoute(mailDraftHumanAuth, gmailBounceAccessInner$),
  },
  {
    route: mailContract.sendDrafts,
    handler: authRoute(mailDraftHumanAuth, sendDraftsInner$),
  },
  {
    route: mailContract.createBatch,
    handler: authRoute(mailDraftLinkAuth, createBatchInner$),
  },
  {
    route: mailContract.getBatch,
    handler: authRoute(mailDraftHumanAuth, getBatchInner$),
    responseTransforms: mailDraftBatchGetIosTransforms,
  },
  {
    route: mailContract.reviewBatch,
    handler: authRoute(mailDraftHumanAuth, reviewBatchInner$),
  },
  {
    route: mailContract.getDraft,
    handler: authRoute(mailDraftHumanAuth, getDraftInner$),
    responseTransforms: mailDraftGetIosTransforms,
  },
  {
    route: mailContract.listReviewedGmailAttachments,
    handler: authRoute(
      mailDraftHumanAuth,
      reviewedAttachment(mailContract.listReviewedGmailAttachments),
    ),
  },
  {
    route: mailContract.getReviewedGmailAttachment,
    handler: authRoute(
      mailDraftHumanAuth,
      reviewedAttachment(mailContract.getReviewedGmailAttachment),
    ),
  },
  {
    route: mailContract.getAttachment,
    handler: authRoute(mailDraftHumanAuth, getAttachmentInner$),
  },
  {
    route: mailContract.deleteDraft,
    handler: authRoute(mailDraftHumanAuth, deleteDraftInner$),
  },
  {
    route: mailContract.sendReviewedDraft,
    handler: authRoute(mailDraftHumanAuth, reviewedAction("send")),
  },
  {
    route: mailContract.readReviewedDraft,
    handler: authRoute(mailDraftHumanAuth, reviewedAction("read")),
  },
  {
    route: mailContract.trashReviewedDraft,
    handler: authRoute(mailDraftHumanAuth, reviewedAction("trash")),
  },
  {
    route: mailContract.sendDraft,
    handler: authRoute(mailDraftHumanAuth, sendDraftInner$),
    responseTransforms: mailDraftSendIosTransforms,
  },
];
