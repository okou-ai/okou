import type {
  MailBounce,
  MailDraftBatchMember,
} from "@okouai/api-contracts/contracts/mail";

/** Bounced recipients of a sent email; the first report per recipient is kept. */
export type MailDraftBounces = readonly MailBounce[];

/** Display only. The address list and message body stay with the provider. */
export type MailRecipientPreview = NonNullable<
  MailDraftBatchMember["recipientPreview"]
>;
