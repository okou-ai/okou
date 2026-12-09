import {
  array,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

export const MAIL_RECIPIENT_DOMAIN_CHECK_FAILED =
  "MAIL_RECIPIENT_DOMAIN_CHECK_FAILED" as const;
export const MAIL_RATE_LIMITED_CODE = "MAIL_RATE_LIMITED" as const;

const mailRecipientDomainIssueSchema = object({
  domain: string(),
  reason: zEnum(["nonexistent", "no_mail", "unavailable"]),
});
export type MailRecipientDomainIssue = zInfer<
  typeof mailRecipientDomainIssueSchema
>;
export const mailRecipientDomainIssuesSchema = array(
  mailRecipientDomainIssueSchema,
).min(1);
