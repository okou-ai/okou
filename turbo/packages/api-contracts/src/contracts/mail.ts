import { mcpElicitationPayloadSchema } from "../validators/mcp-elicitation";
import {
  array,
  boolean,
  discriminatedUnion,
  email,
  literal,
  number,
  object,
  string,
  union,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  mailProviderSchema,
  mailDraftStatusSchema,
  mailReviewDraftSchema,
} from "../validators/mail";
import type {
  mailBounceSchema,
  mailBounceReasonSchema,
} from "../validators/mail";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { connectorAccountMutationIntentSchema } from "./connector-accounts";

export {
  mailProviderSchema,
  mailDraftStatusSchema,
  mailBounceSchema,
  mailBounceReasonSchema,
} from "../validators/mail";

const c = initContract();
const gmailApprovalSchema = object({
  requestId: uuid(),
  payload: mcpElicitationPayloadSchema,
});
export type GmailApproval = zInfer<typeof gmailApprovalSchema>;
const reviewedSendSchema = object({
  messageId: string().min(1),
  answer: object({
    requestId: uuid(),
    choice: string().min(1).max(100),
  }).optional(),
});
export type ReviewedSend = zInfer<typeof reviewedSendSchema>;

export const mailAttachmentSchema = object({
  filename: string(),
  contentType: string(),
  size: number().int().nonnegative(),
  partId: string().optional(),
});

export const mailInlineImageSchema = object({
  contentId: string().min(1),
  partId: string().min(1),
  alt: string(),
});

const mailDraftBaseSchema = mailReviewDraftSchema.extend({
  from: email(),
  fromName: string().optional(),
  body: string(),
  bodyHtml: string().optional(),
  inlineImages: array(mailInlineImageSchema).optional(),
  reconnectConnectionId: uuid().optional(),
  replyTo: string().optional(),
  inReplyTo: string().optional(),
  references: array(string()),
  createdAt: string(),
  updatedAt: string(),
  sentAt: string().optional(),
});

const gmailMailDraftSchema = mailDraftBaseSchema.extend({
  provider: literal("gmail"),
  connectorSlug: literal(["gmail", "google-gmail-mcp"]).optional(),
  gmailDraftId: string(),
  gmailThreadId: string(),
  gmailMessageId: string(),
  sentGmailMessageId: string().optional(),
  // For this message only: omitted means unknown, [] means no attachments.
  // MCP metadata is descriptive only. Revalidate any selection against
  // the Gmail REST message before returning bytes or reporting a size.
  gmailAttachmentMetadata: array(
    object({
      id: string().optional(),
      filename: string().optional(),
      mimeType: string().optional(),
      partId: string().optional(),
    }),
  ).optional(),
  version: literal(3),
  attachments: array(mailAttachmentSchema),
});

const outlookMailDraftSchema = mailDraftBaseSchema.extend({
  provider: literal("outlook"),
  version: literal(3),
  outlookMessageId: string().min(1),
  outlookConversationId: string(),
  outlookWebLink: url().optional(),
  attachments: array(mailAttachmentSchema),
});

export const mailDraftSchema = discriminatedUnion("provider", [
  gmailMailDraftSchema,
  outlookMailDraftSchema,
]);

export const linkMailDraftInputSchema = union([
  // Keep the account-bound shape distinct. An older API must reject it
  // instead of stripping the connection ID and linking the default mailbox.
  object({
    threadId: uuid(),
    resumePrompt: string()
      .trim()
      .min(1)
      .refine((value) => {
        return [...value].length <= 200;
      })
      .optional(),
    provider: literal("gmail"),
    draftId: string().min(1),
    connectionId: uuid(),
  }).strict(),
  object({
    threadId: uuid(),
    resumePrompt: string()
      .trim()
      .min(1)
      .refine((value) => {
        return [...value].length <= 200;
      })
      .optional(),
    provider: literal("gmail").optional(),
    gmailDraftId: string().min(1),
  }).strict(),
  object({
    threadId: uuid(),
    resumePrompt: string()
      .trim()
      .min(1)
      .refine((value) => {
        return [...value].length <= 200;
      })
      .optional(),
    provider: literal("outlook"),
    outlookMessageId: string().min(1),
  }),
]);

const mailDraftResponseSchema = object({
  mailDraftId: uuid(),
  mailDraftUrl: url(),
  mailDraft: mailDraftSchema,
});

const mailLinkResponseSchema = mailDraftResponseSchema.pick({
  mailDraftId: true,
  mailDraftUrl: true,
});

const mailDraftPathParamsSchema = object({
  mailDraftId: uuid(),
});

/** Order and duplicates are normalized by the shared batch schema. */
const createMailDraftBatchInputSchema = object({
  threadId: uuid(),
  mailDraftIds: array(uuid()).min(1),
  title: string(),
});

/**
 * Provider and status are null when the member no longer exists or is not
 * yours. `bounced` is present only when a sent member bounced.
 */
const mailDraftBatchMemberSchema = object({
  mailDraftId: uuid(),
  provider: mailProviderSchema.nullable(),
  status: mailDraftStatusSchema.nullable(),
  bounced: boolean().optional(),
});

/** Members keep the order the batch was created with. */
const mailDraftBatchSchema = object({
  title: string(),
  drafts: array(mailDraftBatchMemberSchema).min(1),
});

const mailDraftAttachmentPathParamsSchema = mailDraftPathParamsSchema.extend({
  partId: string().min(1),
});

/** `bounced` is present only when a sent email bounced. */
export const threadMailSummarySchema = object({
  gmailReview: literal("trashing").optional(),
  gmailMessageId: string().optional(),
  mailDraftId: uuid(),
  // The manager can route a selection to Gmail review without loading every draft.
  provider: mailProviderSchema.optional(),
  status: zEnum(["draft", "queued", "sending", "sent"]),
  subject: string(),
  from: string(),
  createdAt: string(),
  bounced: boolean().optional(),
});

const gmailBounceAccessSchema = discriminatedUnion("kind", [
  object({ kind: literal("ready") }),
  object({
    kind: literal("connect"),
    email: string(),
    account: discriminatedUnion("intent", [
      object({ intent: literal("add") }),
      object({ intent: literal("reconnect"), connectionId: uuid() }),
    ]),
  }),
]);
export type GmailBounceAccess = zInfer<typeof gmailBounceAccessSchema>;

const sendMailDraftsInputSchema = object({
  mailDraftIds: array(uuid()).min(1),
});

export const sendMailDraftBatchOutcomeSchema = zEnum([
  "sent",
  "queued",
  "sending",
  "deleted",
  "failed",
  "rate_limited",
  "not_started",
  "skipped",
]);

const sendMailDraftBatchItemSchema = object({
  mailDraftId: uuid(),
  outcome: sendMailDraftBatchOutcomeSchema,
  mailDraft: mailDraftSchema.optional(),
  message: string().optional(),
});

const sendMailDraftsResponseSchema = object({
  results: array(sendMailDraftBatchItemSchema),
});

const reviewedAttachmentRequest = object({
  messageId: string().min(1),
  authorizedConnectionId: uuid().optional(),
}).strict();

const reviewedAttachmentFile = object({
  filename: string().min(1),
  partId: string().optional(),
}).strict();

export type ReviewedAttachmentFile = zInfer<typeof reviewedAttachmentFile>;

const gmailAttachmentConnection = object({
  email: string(),
  account: connectorAccountMutationIntentSchema,
});
export type GmailAttachmentConnection = zInfer<
  typeof gmailAttachmentConnection
>;

const reviewedAttachmentErrors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema.extend({
    connection: gmailAttachmentConnection.optional(),
  }),
  503: apiErrorSchema,
};

export const mailContract = c.router({
  listThreadMail: {
    method: "GET",
    path: "/api/mail/threads/:threadId/drafts",
    headers: authHeadersSchema,
    pathParams: object({ threadId: uuid() }),
    responses: {
      200: object({ mails: array(threadMailSummarySchema) }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "List all active drafts and sent emails linked to a chat thread",
  },
  linkDraft: {
    method: "POST",
    path: "/api/mail/drafts/link",
    headers: authHeadersSchema,
    body: linkMailDraftInputSchema,
    responses: {
      200: mailLinkResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Link an existing email draft to a web chat thread",
  },
  getDraft: {
    method: "GET",
    path: "/api/mail/drafts/:mailDraftId",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    responses: {
      200: mailDraftResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Get an email draft by ID",
  },
  listReviewedGmailAttachments: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/gmail-attachments",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: reviewedAttachmentRequest,
    responses: {
      200: object({ attachments: array(mailAttachmentSchema) }),
      ...reviewedAttachmentErrors,
    },
    summary: "List attachments on request for the displayed Gmail message",
  },
  getReviewedGmailAttachment: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/gmail-attachments/content",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: reviewedAttachmentRequest.extend({ file: reviewedAttachmentFile }),
    responses: {
      200: c.otherResponse({
        contentType: "application/octet-stream",
        body: c.type<Blob>(),
      }),
      ...reviewedAttachmentErrors,
    },
    summary: "Read one attachment from the displayed Gmail message",
  },
  getAttachment: {
    method: "GET",
    path: "/api/mail/drafts/:mailDraftId/attachments/:partId",
    headers: authHeadersSchema,
    pathParams: mailDraftAttachmentPathParamsSchema,
    responses: {
      200: c.otherResponse({
        contentType: "application/octet-stream",
        body: c.type<Blob>(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Get an email attachment",
  },
  deleteDraft: {
    method: "DELETE",
    path: "/api/mail/drafts/:mailDraftId",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: c.noBody(),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Delete an email draft",
  },
  createBatch: {
    method: "POST",
    path: "/api/mail/batches",
    headers: authHeadersSchema,
    body: createMailDraftBatchInputSchema,
    responses: {
      200: object({ batchId: uuid(), batchUrl: url() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Store an ordered email review batch and return its short link",
  },
  getBatch: {
    method: "GET",
    path: "/api/mail/batches/:batchId",
    headers: authHeadersSchema,
    pathParams: object({ batchId: uuid() }),
    responses: {
      200: mailDraftBatchSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Get an email review batch's title and its drafts' current statuses, in order",
  },
  reviewBatch: {
    method: "GET",
    path: "/api/mail/batches/:batchId/review",
    headers: authHeadersSchema,
    pathParams: object({ batchId: uuid() }),
    responses: {
      200: c.otherResponse({
        contentType: "application/x-ndjson",
        body: c.type<ReadableStream<Uint8Array>>(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Stream verified email headers for a stored batch",
  },
  readReviewedDraft: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/read-reviewed",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: reviewedSendSchema,
    responses: {
      200: mailDraftResponseSchema,
      202: gmailApprovalSchema,
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Request or resume a Gmail preview",
  },
  trashReviewedDraft: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/trash-reviewed",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: reviewedSendSchema,
    responses: {
      200: mailDraftResponseSchema,
      202: gmailApprovalSchema,
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Request or resume moving one Gmail draft to Trash",
  },
  sendReviewedDraft: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/send-reviewed",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: reviewedSendSchema,
    responses: {
      200: mailDraftResponseSchema,
      202: gmailApprovalSchema,
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Request or resume a reviewed Gmail send",
  },
  sendDraft: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/send",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: c.noBody(),
    responses: {
      200: mailDraftResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Send a linked email draft",
  },
  gmailBounceAccess: {
    method: "POST",
    path: "/api/mail/drafts/:mailDraftId/gmail-bounce-access",
    headers: authHeadersSchema,
    pathParams: mailDraftPathParamsSchema,
    body: object({
      sentMessageId: string().min(1),
      authorizedConnectionId: uuid().optional(),
    }),
    responses: {
      200: gmailBounceAccessSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Check the mailbox grant for a pending Gmail bounce check",
  },
  sendDrafts: {
    method: "POST",
    path: "/api/mail/drafts/send",
    headers: authHeadersSchema,
    body: sendMailDraftsInputSchema,
    responses: {
      200: sendMailDraftsResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Send one or more linked email drafts, sending the first Gmail draft immediately and queueing remaining Gmail drafts",
  },
});

export type MailProvider = zInfer<typeof mailProviderSchema>;
export type MailDraftStatus = zInfer<typeof mailDraftStatusSchema>;
export type MailBounce = zInfer<typeof mailBounceSchema>;
export type MailBounceReason = zInfer<typeof mailBounceReasonSchema>;
export type MailAttachment = zInfer<typeof mailAttachmentSchema>;
export type MailInlineImage = zInfer<typeof mailInlineImageSchema>;
export type MailDraft = zInfer<typeof mailDraftSchema>;
export type ThreadMailSummary = zInfer<typeof threadMailSummarySchema>;
export type MailContract = typeof mailContract;

export type LinkMailDraftInput = zInfer<typeof linkMailDraftInputSchema>;
export type CreateMailDraftBatchInput = zInfer<
  typeof createMailDraftBatchInputSchema
>;
export type MailDraftBatchMember = zInfer<typeof mailDraftBatchMemberSchema>;
export type StoredMailDraftBatch = zInfer<typeof mailDraftBatchSchema>;
export type SendMailDraftBatchOutcome = zInfer<
  typeof sendMailDraftBatchOutcomeSchema
>;
export type SendMailDraftBatchItem = zInfer<
  typeof sendMailDraftBatchItemSchema
>;
export type SendMailDraftsResponse = zInfer<
  typeof sendMailDraftsResponseSchema
>;
