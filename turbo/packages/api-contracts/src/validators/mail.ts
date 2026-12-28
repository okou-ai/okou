import {
  array,
  boolean,
  email,
  literal,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

export const GMAIL_DRAFT_READ_TIMEOUT_CODE =
  "GMAIL_DRAFT_READ_TIMEOUT" as const;
export const GMAIL_DRAFT_UNVERIFIED_CODE = "GMAIL_DRAFT_UNVERIFIED" as const;
export const GMAIL_REVIEW_STALE_CODE = "GMAIL_REVIEW_STALE" as const;
export const MAIL_RATE_LIMITED_CODE = "MAIL_RATE_LIMITED" as const;

/**
 * The provider declined a send without sending the email. The draft is
 * unchanged and can be sent again.
 */
export const MAIL_SEND_TEMPORARILY_REJECTED_CODE =
  "MAIL_SEND_TEMPORARILY_REJECTED" as const;

export const mailProviderSchema = zEnum(["gmail", "outlook"]);

export const mailDraftStatusSchema = zEnum([
  "draft",
  "queued",
  "sending",
  "sent",
  "deleted",
]);

/** Why delivery to a recipient failed, from the bounce's SMTP status code. */
export const mailBounceReasonSchema = zEnum([
  "address_not_found",
  "domain_not_found",
  "mailbox_full",
  "rejected",
  "sending_limit",
  "undeliverable",
]);

/** A recipient that a delivery status notification reported as failed. */
export const mailBounceSchema = object({
  recipient: string(),
  reason: mailBounceReasonSchema,
  bouncedAt: string(),
});

export const mailReviewDraftSchema = object({
  provider: mailProviderSchema,
  to: array(email()),
  cc: array(email()),
  bcc: array(email()),
  subject: string(),
  accessStatus: zEnum(["ready", "reconnect"]).optional(),
  status: mailDraftStatusSchema,
  detailAvailable: boolean(),
  // A Gmail review can require a separate read approval. Pending trash
  // remains unavailable until Google confirms the single-message move.
  gmailReview: zEnum(["ready", "approval", "trashing", "trashed"]).optional(),
  gmailMessageId: string().optional(),
  /** Present only after a sent email bounced for at least one recipient. */
  bounces: array(mailBounceSchema).optional(),
});
export type MailReviewDraft = zInfer<typeof mailReviewDraftSchema>;
export const mailReviewItemSchema = object({
  mailDraftId: uuid(),
  draft: mailReviewDraftSchema.nullable(),
  failed: literal(true).optional(),
});
