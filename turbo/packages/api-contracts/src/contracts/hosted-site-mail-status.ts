import {
  array,
  boolean,
  iso,
  object,
  record,
  uuid,
  type infer as zInfer,
} from "zod";
import {
  mailBounceReasonSchema,
  mailDraftStatusSchema,
} from "../validators/mail";

/** Same-origin read-only status lookup for owned mail drafts on a hosted site. */
export const HOSTED_SITE_MAIL_STATUS_PATH = "/.okou/mail-status";
export const HOSTED_SITE_MAIL_STATUS_MAX_IDS = 200;

export const hostedSiteMailStatusRequestSchema = object({
  mailDraftIds: array(uuid()).min(1).max(HOSTED_SITE_MAIL_STATUS_MAX_IDS),
});
export type HostedSiteMailStatusRequest = zInfer<
  typeof hostedSiteMailStatusRequestSchema
>;

export const hostedSiteMailDraftStatusSchema = object({
  status: mailDraftStatusSchema,
  sentAt: iso.datetime().nullable(),
  bounced: boolean(),
  bounceReasons: array(mailBounceReasonSchema),
});
export type HostedSiteMailDraftStatus = zInfer<
  typeof hostedSiteMailDraftStatusSchema
>;

export const hostedSiteMailStatusResponseSchema = object({
  statuses: record(uuid(), hostedSiteMailDraftStatusSchema),
});
export type HostedSiteMailStatusResponse = zInfer<
  typeof hostedSiteMailStatusResponseSchema
>;
