import {
  array,
  boolean,
  coerce,
  email,
  iso,
  literal,
  number,
  object,
  record,
  string,
  union,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { mailBounceSchema, mailDraftStatusSchema } from "../validators/mail";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

// ---------------------------------------------------------------------------
// Shared Enums & JSONB Contract Schemas
// ---------------------------------------------------------------------------

export const campaignStatusSchema = zEnum([
  "sourcing",
  "draft",
  "running",
  "paused",
  "completed",
]);

export const campaignContactStatusSchema = zEnum([
  "ready",
  "contacted",
  "replied",
  "meeting",
  "on_hold",
  "paused",
  "closed",
]);

export const campaignEmailTabSchema = zEnum([
  "all",
  "drafts",
  "queued",
  "sent",
  "replied",
]);

export const campaignEmailDeliveryStateSchema = zEnum([
  "draft",
  "queued",
  "sent",
  "replied",
  "skipped",
]);

export const peopleFormFieldTypeSchema = zEnum([
  "text",
  "number",
  "single_select",
  "multi_select",
  "tags",
]);

export const peopleFormValueSchema = union([
  string(),
  number(),
  array(string()),
]);

export const peopleFormFieldOptionSchema = object({
  value: string().trim().min(1).max(120),
  label: string().trim().min(1).max(160),
  description: string().trim().max(240).optional(),
});

export const peopleFormFieldSchema = object({
  key: string().trim().min(1).max(80),
  label: string().trim().min(1).max(160),
  type: peopleFormFieldTypeSchema,
  placeholder: string().trim().max(160).optional(),
  required: boolean().optional(),
  options: array(peopleFormFieldOptionSchema).max(50).optional(),
  allowCustom: boolean().optional(),
  defaultValue: peopleFormValueSchema.optional(),
});

export const peopleFormValuesSchema = record(string(), peopleFormValueSchema);

export const campaignPersonaFieldSchema = object({
  key: string().trim().min(1).max(80),
  label: string().trim().min(1).max(120),
  value: string().trim().min(1).max(2000),
});

export const campaignPersonaSchema = array(campaignPersonaFieldSchema).max(24);

export const campaignEmailTemplateSchema = object({
  key: string().trim().min(1).max(80),
  label: string().trim().min(1).max(120),
  recommended: boolean().optional(),
  subject: string().trim().min(1).max(300),
  body: string().trim().min(1).max(20_000),
  attachment: string().trim().max(500).optional(),
});

export const campaignEmailTemplatesSchema = array(
  campaignEmailTemplateSchema,
).max(12);

export const campaignFollowUpDaysSchema = array(
  number().int().min(1).max(365),
).max(10);

export const campaignContactProfileValueSchema = union([
  string(),
  number(),
  array(string()),
]);

export const campaignContactProfileFieldSchema = object({
  key: string().trim().min(1).max(80),
  label: string().trim().min(1).max(120),
  value: campaignContactProfileValueSchema,
});

export const campaignContactProfileSchema = array(
  campaignContactProfileFieldSchema,
).max(40);

// ---------------------------------------------------------------------------
// People Forms
// ---------------------------------------------------------------------------

export const peopleFormSchema = object({
  id: uuid(),
  chatThreadId: uuid(),
  title: string(),
  confirmLabel: string().nullable(),
  fields: array(peopleFormFieldSchema),
  values: peopleFormValuesSchema.nullable(),
  isConfirmed: boolean(),
  createdAt: string(),
  updatedAt: string(),
});

export const createPeopleFormInputSchema = object({
  threadId: uuid(),
  title: string().trim().min(1).max(140),
  confirmLabel: string().trim().min(1).max(60).optional(),
  fields: array(peopleFormFieldSchema).min(1).max(16),
});

export const confirmPeopleFormInputSchema = object({
  values: peopleFormValuesSchema,
});

export const peopleFormResponseSchema = object({
  formId: uuid(),
  formUrl: url(),
  form: peopleFormSchema,
});

// ---------------------------------------------------------------------------
// Sender Connectors & Email Strategies
// ---------------------------------------------------------------------------

export const campaignSenderConnectorSlugSchema = zEnum([
  "gmail",
  "outlook-mail",
]);

export const campaignSenderConnectorSchema = object({
  id: uuid(),
  connectorSlug: campaignSenderConnectorSlugSchema,
  displayName: string().nullable(),
  externalEmail: string().nullable(),
  isDefault: boolean(),
  needsReconnect: boolean(),
});

export const campaignEmailStrategySchema = object({
  id: uuid(),
  strategy: string(),
  followUpDays: campaignFollowUpDaysSchema,
  senderConnectorId: uuid().nullable(),
  sender: campaignSenderConnectorSchema.nullable(),
  templates: campaignEmailTemplatesSchema,
  createdAt: string(),
  updatedAt: string(),
});

export const createCampaignEmailStrategyInputSchema = object({
  campaignId: uuid().optional(),
  strategy: string().trim().min(1).max(80),
  followUpDays: campaignFollowUpDaysSchema.optional(),
  senderConnectorId: uuid().nullable().optional(),
  templates: campaignEmailTemplatesSchema.min(1),
});

export const updateCampaignEmailStrategyInputSchema = object({
  strategy: string().trim().min(1).max(80).optional(),
  followUpDays: campaignFollowUpDaysSchema.optional(),
  senderConnectorId: uuid().nullable().optional(),
  templates: campaignEmailTemplatesSchema.min(1).optional(),
});

export const campaignEmailStrategyResponseSchema = object({
  strategyId: uuid(),
  strategyUrl: url(),
  emailStrategy: campaignEmailStrategySchema,
});

export const listCampaignSenderConnectorsResponseSchema = object({
  connectors: array(campaignSenderConnectorSchema),
  defaultConnectorId: uuid().nullable(),
});

// ---------------------------------------------------------------------------
// Campaign Contacts
// ---------------------------------------------------------------------------

export const campaignContactSchema = object({
  id: uuid(),
  campaignId: uuid(),
  name: string(),
  email: string().nullable(),
  status: campaignContactStatusSchema,
  profile: campaignContactProfileSchema,
  createdAt: string(),
  updatedAt: string(),
});

export const createCampaignContactItemSchema = object({
  name: string().trim().min(1).max(160),
  email: email().max(320).nullable().optional(),
  status: campaignContactStatusSchema.optional(),
  profile: campaignContactProfileSchema.optional(),
});

export const addCampaignContactsInputSchema = object({
  contacts: array(createCampaignContactItemSchema).min(1).max(200),
  onEmailConflict: zEnum(["skip", "update"]).optional(),
});

export const addCampaignContactsResponseSchema = object({
  campaignId: uuid(),
  addedCount: number().int().nonnegative(),
  updatedCount: number().int().nonnegative(),
  skippedDuplicateCount: number().int().nonnegative(),
  contacts: array(campaignContactSchema),
});

export const updateCampaignContactInputSchema = object({
  name: string().trim().min(1).max(160).optional(),
  email: email().max(320).nullable().optional(),
  status: campaignContactStatusSchema.optional(),
  profile: campaignContactProfileSchema.optional(),
});

export const campaignContactResponseSchema = object({
  contact: campaignContactSchema,
});

// ---------------------------------------------------------------------------
// Campaign Emails
// ---------------------------------------------------------------------------

export const campaignEmailDraftInfoSchema = object({
  id: uuid(),
  provider: zEnum(["gmail", "outlook"]),
  status: mailDraftStatusSchema.nullable(),
  subject: string().nullable(),
  senderName: string().nullable(),
  senderAddress: string().nullable(),
  sentAt: string().nullable(),
  gmailThreadId: string().nullable(),
  outlookConversationId: string().nullable(),
  bounces: array(mailBounceSchema).nullable(),
});

export const campaignEmailSchema = object({
  id: uuid(),
  campaignId: uuid(),
  contactId: uuid(),
  contactName: string(),
  contactEmail: string().nullable(),
  contactStatus: campaignContactStatusSchema,
  mailDraftId: uuid().nullable(),
  sequenceStep: number().int().nonnegative(),
  delayDays: number().int().nonnegative(),
  subject: string().nullable(),
  body: string().nullable(),
  scheduledAt: string().nullable(),
  repliedAt: string().nullable(),
  skippedAt: string().nullable(),
  deliveryState: campaignEmailDeliveryStateSchema,
  mailDraft: campaignEmailDraftInfoSchema.nullable(),
  createdAt: string(),
  updatedAt: string(),
});

export const upsertCampaignEmailItemSchema = object({
  contactId: uuid(),
  sequenceStep: number().int().min(0).max(20),
  delayDays: number().int().min(0).max(365).optional(),
  mailDraftId: uuid().nullable().optional(),
  subject: string().trim().min(1).max(300).nullable().optional(),
  body: string().trim().min(1).max(20_000).nullable().optional(),
  scheduledAt: iso.datetime().nullable().optional(),
});

export const upsertCampaignEmailsInputSchema = object({
  emails: array(upsertCampaignEmailItemSchema).min(1).max(200),
});

export const updateCampaignEmailInputSchema = object({
  delayDays: number().int().min(0).max(365).optional(),
  mailDraftId: uuid().nullable().optional(),
  subject: string().trim().min(1).max(300).nullable().optional(),
  body: string().trim().min(1).max(20_000).nullable().optional(),
  scheduledAt: iso.datetime().nullable().optional(),
  skippedAt: iso.datetime().nullable().optional(),
});

export const campaignEmailCountsSchema = object({
  all: number().int().nonnegative(),
  drafts: number().int().nonnegative(),
  queued: number().int().nonnegative(),
  sent: number().int().nonnegative(),
  replied: number().int().nonnegative(),
  skipped: number().int().nonnegative(),
});

export const listCampaignEmailsQuerySchema = object({
  contactId: uuid().optional(),
  tab: campaignEmailTabSchema.optional(),
});

export const listCampaignEmailsResponseSchema = object({
  campaignId: uuid(),
  emails: array(campaignEmailSchema),
  counts: campaignEmailCountsSchema,
});

export const campaignEmailResponseSchema = object({
  email: campaignEmailSchema,
});

// ---------------------------------------------------------------------------
// Campaigns
// ---------------------------------------------------------------------------

export const campaignCountsSchema = object({
  totalContacts: number().int().nonnegative(),
  readyContacts: number().int().nonnegative(),
  contactedContacts: number().int().nonnegative(),
  repliedContacts: number().int().nonnegative(),
  meetingContacts: number().int().nonnegative(),
  draftEmails: number().int().nonnegative(),
  queuedEmails: number().int().nonnegative(),
  sentEmails: number().int().nonnegative(),
  repliedEmails: number().int().nonnegative(),
});

export const campaignSummarySchema = object({
  id: uuid(),
  title: string(),
  status: campaignStatusSchema,
  persona: campaignPersonaSchema.nullable(),
  emailStrategyId: uuid().nullable(),
  campaignUrl: url(),
  counts: campaignCountsSchema,
  createdAt: string(),
  updatedAt: string(),
});

export const campaignDetailSchema = object({
  id: uuid(),
  title: string(),
  status: campaignStatusSchema,
  persona: campaignPersonaSchema.nullable(),
  emailStrategyId: uuid().nullable(),
  threadIds: array(uuid()),
  emailStrategy: campaignEmailStrategySchema.nullable(),
  contacts: array(campaignContactSchema),
  emails: array(campaignEmailSchema),
  counts: campaignCountsSchema,
  createdAt: string(),
  updatedAt: string(),
});

export const listCampaignsQuerySchema = object({
  threadId: uuid().optional(),
  status: campaignStatusSchema.optional(),
  limit: coerce.number().int().min(1).max(100).optional(),
});

export const listCampaignsResponseSchema = object({
  campaigns: array(campaignSummarySchema),
});

export const createCampaignInputSchema = object({
  title: string().trim().min(1).max(140),
  threadId: uuid().optional(),
  status: zEnum(["sourcing", "draft"]).optional(),
  persona: campaignPersonaSchema.nullable().optional(),
  emailStrategyId: uuid().nullable().optional(),
});

export const updateCampaignInputSchema = object({
  title: string().trim().min(1).max(140).optional(),
  status: campaignStatusSchema.optional(),
  persona: campaignPersonaSchema.nullable().optional(),
  emailStrategyId: uuid().nullable().optional(),
});

export const campaignResponseSchema = object({
  campaignId: uuid(),
  campaignUrl: url(),
  campaign: campaignDetailSchema,
});

export const linkCampaignThreadInputSchema = object({
  threadId: uuid(),
});

export const linkCampaignThreadResponseSchema = object({
  campaignId: uuid(),
  threadId: uuid(),
  linked: literal(true),
});

export const mergeCampaignInputSchema = object({
  targetCampaignId: uuid(),
  contactIds: array(uuid()).min(1).max(200).optional(),
  deleteSource: boolean().optional(),
});

export const mergeCampaignResponseSchema = object({
  targetCampaignId: uuid(),
  targetCampaignUrl: url(),
  mergedCount: number().int().nonnegative(),
  skippedDuplicateCount: number().int().nonnegative(),
  sourceDeleted: boolean(),
  campaign: campaignDetailSchema,
});

// ---------------------------------------------------------------------------
// Router Contract
// ---------------------------------------------------------------------------

export const campaignContract = c.router({
  // People Forms
  createForm: {
    method: "POST",
    path: "/api/campaigns/forms",
    headers: authHeadersSchema,
    body: createPeopleFormInputSchema,
    responses: {
      200: peopleFormResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create a criteria clarification form card for a chat thread",
  },
  getForm: {
    method: "GET",
    path: "/api/campaigns/forms/:formId",
    headers: authHeadersSchema,
    pathParams: object({ formId: uuid() }),
    responses: {
      200: peopleFormResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read a criteria clarification form and any confirmed values",
  },
  confirmForm: {
    method: "POST",
    path: "/api/campaigns/forms/:formId/confirm",
    headers: authHeadersSchema,
    pathParams: object({ formId: uuid() }),
    body: confirmPeopleFormInputSchema,
    responses: {
      200: peopleFormResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Confirm user-submitted criteria values for a form",
  },

  // Sender Connectors & Email Strategies
  listSenderConnectors: {
    method: "GET",
    path: "/api/campaigns/sender-connectors",
    headers: authHeadersSchema,
    responses: {
      200: listCampaignSenderConnectorsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "List connected Gmail/Outlook mail accounts available as sender",
  },
  createEmailStrategy: {
    method: "POST",
    path: "/api/campaigns/email-strategies",
    headers: authHeadersSchema,
    body: createCampaignEmailStrategyInputSchema,
    responses: {
      200: campaignEmailStrategyResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create an email strategy and optionally attach it to a campaign",
  },
  getEmailStrategy: {
    method: "GET",
    path: "/api/campaigns/email-strategies/:strategyId",
    headers: authHeadersSchema,
    pathParams: object({ strategyId: uuid() }),
    responses: {
      200: campaignEmailStrategyResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read an email strategy with resolved sender connector details",
  },
  updateEmailStrategy: {
    method: "PATCH",
    path: "/api/campaigns/email-strategies/:strategyId",
    headers: authHeadersSchema,
    pathParams: object({ strategyId: uuid() }),
    body: updateCampaignEmailStrategyInputSchema,
    responses: {
      200: campaignEmailStrategyResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Update email strategy selection, follow-up days, sender, or templates",
  },

  // Campaigns
  listCampaigns: {
    method: "GET",
    path: "/api/campaigns",
    headers: authHeadersSchema,
    query: listCampaignsQuerySchema,
    responses: {
      200: listCampaignsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "List owned campaigns or campaigns linked to a chat thread",
  },
  createCampaign: {
    method: "POST",
    path: "/api/campaigns",
    headers: authHeadersSchema,
    body: createCampaignInputSchema,
    responses: {
      200: campaignResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create a campaign and optionally link it to a chat thread",
  },
  getCampaign: {
    method: "GET",
    path: "/api/campaigns/:campaignId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    responses: {
      200: campaignResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read campaign details including contacts, strategy, and emails",
  },
  updateCampaign: {
    method: "PATCH",
    path: "/api/campaigns/:campaignId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    body: updateCampaignInputSchema,
    responses: {
      200: campaignResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Update campaign title, status, persona, or email strategy",
  },
  deleteCampaign: {
    method: "DELETE",
    path: "/api/campaigns/:campaignId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Delete an owned campaign",
  },
  linkCampaignThread: {
    method: "POST",
    path: "/api/campaigns/:campaignId/threads",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    body: linkCampaignThreadInputSchema,
    responses: {
      200: linkCampaignThreadResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Link a campaign to a chat thread (N:M)",
  },
  mergeCampaign: {
    method: "POST",
    path: "/api/campaigns/:campaignId/merge",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    body: mergeCampaignInputSchema,
    responses: {
      200: mergeCampaignResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Merge contacts and thread links from a source campaign into a target campaign",
  },

  // Contacts
  addContacts: {
    method: "POST",
    path: "/api/campaigns/:campaignId/contacts",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    body: addCampaignContactsInputSchema,
    responses: {
      200: addCampaignContactsResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Add contacts to a campaign with case-insensitive email deduplication",
  },
  updateContact: {
    method: "PATCH",
    path: "/api/campaigns/:campaignId/contacts/:contactId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid(), contactId: uuid() }),
    body: updateCampaignContactInputSchema,
    responses: {
      200: campaignContactResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Update a campaign contact's name, email, status, or profile",
  },
  deleteContact: {
    method: "DELETE",
    path: "/api/campaigns/:campaignId/contacts/:contactId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid(), contactId: uuid() }),
    responses: {
      204: c.noBody(),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Delete a contact from a campaign",
  },

  // Emails
  listEmails: {
    method: "GET",
    path: "/api/campaigns/:campaignId/emails",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    query: listCampaignEmailsQuerySchema,
    responses: {
      200: listCampaignEmailsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "List campaign email sequence rows joined with mail_drafts status",
  },
  upsertEmails: {
    method: "POST",
    path: "/api/campaigns/:campaignId/emails",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid() }),
    body: upsertCampaignEmailsInputSchema,
    responses: {
      200: listCampaignEmailsResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Upsert step 0 draft bindings or pre-generated follow-up emails",
  },
  updateEmail: {
    method: "PATCH",
    path: "/api/campaigns/:campaignId/emails/:emailId",
    headers: authHeadersSchema,
    pathParams: object({ campaignId: uuid(), emailId: uuid() }),
    body: updateCampaignEmailInputSchema,
    responses: {
      200: campaignEmailResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Update a campaign email's copy, delay, schedule, or skip state",
  },
});

export type CampaignContract = typeof campaignContract;

export type CampaignStatus = zInfer<typeof campaignStatusSchema>;
export type CampaignContactStatus = zInfer<typeof campaignContactStatusSchema>;
export type CampaignEmailTab = zInfer<typeof campaignEmailTabSchema>;
export type CampaignEmailDeliveryState = zInfer<
  typeof campaignEmailDeliveryStateSchema
>;
export type PeopleFormFieldType = zInfer<typeof peopleFormFieldTypeSchema>;
export type PeopleFormValue = zInfer<typeof peopleFormValueSchema>;
export type PeopleFormFieldOption = zInfer<typeof peopleFormFieldOptionSchema>;
export type PeopleFormField = zInfer<typeof peopleFormFieldSchema>;
export type PeopleFormValues = zInfer<typeof peopleFormValuesSchema>;
export type PeopleForm = zInfer<typeof peopleFormSchema>;
export type CreatePeopleFormInput = zInfer<typeof createPeopleFormInputSchema>;
export type ConfirmPeopleFormInput = zInfer<
  typeof confirmPeopleFormInputSchema
>;
export type PeopleFormResponse = zInfer<typeof peopleFormResponseSchema>;
export type CampaignPersonaField = zInfer<typeof campaignPersonaFieldSchema>;
export type CampaignPersona = zInfer<typeof campaignPersonaSchema>;
export type CampaignEmailTemplate = zInfer<typeof campaignEmailTemplateSchema>;
export type CampaignSenderConnector = zInfer<
  typeof campaignSenderConnectorSchema
>;
export type CampaignEmailStrategy = zInfer<typeof campaignEmailStrategySchema>;
export type CreateCampaignEmailStrategyInput = zInfer<
  typeof createCampaignEmailStrategyInputSchema
>;
export type UpdateCampaignEmailStrategyInput = zInfer<
  typeof updateCampaignEmailStrategyInputSchema
>;
export type CampaignEmailStrategyResponse = zInfer<
  typeof campaignEmailStrategyResponseSchema
>;
export type ListCampaignSenderConnectorsResponse = zInfer<
  typeof listCampaignSenderConnectorsResponseSchema
>;
export type CampaignContactProfileField = zInfer<
  typeof campaignContactProfileFieldSchema
>;
export type CampaignContactProfile = zInfer<
  typeof campaignContactProfileSchema
>;
export type CampaignContact = zInfer<typeof campaignContactSchema>;
export type CreateCampaignContactItem = zInfer<
  typeof createCampaignContactItemSchema
>;
export type AddCampaignContactsInput = zInfer<
  typeof addCampaignContactsInputSchema
>;
export type AddCampaignContactsResponse = zInfer<
  typeof addCampaignContactsResponseSchema
>;
export type UpdateCampaignContactInput = zInfer<
  typeof updateCampaignContactInputSchema
>;
export type CampaignEmailDraftInfo = zInfer<
  typeof campaignEmailDraftInfoSchema
>;
export type CampaignEmail = zInfer<typeof campaignEmailSchema>;
export type UpsertCampaignEmailItem = zInfer<
  typeof upsertCampaignEmailItemSchema
>;
export type UpsertCampaignEmailsInput = zInfer<
  typeof upsertCampaignEmailsInputSchema
>;
export type UpdateCampaignEmailInput = zInfer<
  typeof updateCampaignEmailInputSchema
>;
export type CampaignEmailCounts = zInfer<typeof campaignEmailCountsSchema>;
export type ListCampaignEmailsQuery = zInfer<
  typeof listCampaignEmailsQuerySchema
>;
export type ListCampaignEmailsResponse = zInfer<
  typeof listCampaignEmailsResponseSchema
>;
export type CampaignCounts = zInfer<typeof campaignCountsSchema>;
export type CampaignSummary = zInfer<typeof campaignSummarySchema>;
export type CampaignDetail = zInfer<typeof campaignDetailSchema>;
export type ListCampaignsQuery = zInfer<typeof listCampaignsQuerySchema>;
export type ListCampaignsResponse = zInfer<typeof listCampaignsResponseSchema>;
export type CreateCampaignInput = zInfer<typeof createCampaignInputSchema>;
export type UpdateCampaignInput = zInfer<typeof updateCampaignInputSchema>;
export type CampaignResponse = zInfer<typeof campaignResponseSchema>;
export type LinkCampaignThreadInput = zInfer<
  typeof linkCampaignThreadInputSchema
>;
export type LinkCampaignThreadResponse = zInfer<
  typeof linkCampaignThreadResponseSchema
>;
export type MergeCampaignInput = zInfer<typeof mergeCampaignInputSchema>;
export type MergeCampaignResponse = zInfer<typeof mergeCampaignResponseSchema>;
