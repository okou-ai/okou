import type { MailBounce } from "@okouai/api-contracts/contracts/mail";

/** Bounced recipients of a sent email; the first report per recipient is kept. */
export type MailDraftBounces = readonly MailBounce[];
