import {
  array,
  boolean,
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

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

// ---------------------------------------------------------------------------
// Dynamic Form Schemas
// ---------------------------------------------------------------------------

export const peopleFormFieldTypeSchema = zEnum([
  "single_select",
  "multi_select",
  "tags",
  "text",
  "number",
]);

export const peopleFormFieldOptionSchema = object({
  value: string().min(1).max(120),
  label: string().min(1).max(160),
  description: string().max(240).optional(),
});

export const peopleFormAnswerValueSchema = union([
  string(),
  number(),
  boolean(),
  array(string()),
]);

export const peopleFormFieldSchema = object({
  key: string().min(1).max(80),
  label: string().min(1).max(160),
  type: peopleFormFieldTypeSchema,
  description: string().max(320).optional(),
  placeholder: string().max(160).optional(),
  required: boolean().optional(),
  options: array(peopleFormFieldOptionSchema).max(30).optional(),
  defaultValue: peopleFormAnswerValueSchema.optional(),
});

export const peopleFormStatusSchema = zEnum([
  "pending",
  "submitted",
  "dismissed",
]);

export const peopleFormAnswersSchema = record(
  string(),
  peopleFormAnswerValueSchema,
);

export const peopleFormSchema = object({
  id: uuid(),
  chatThreadId: uuid(),
  skillSlug: string().nullable(),
  title: string(),
  description: string().nullable(),
  submitLabel: string().nullable(),
  fields: array(peopleFormFieldSchema),
  status: peopleFormStatusSchema,
  answers: peopleFormAnswersSchema.nullable(),
  submittedAt: string().nullable(),
  createdAt: string(),
  updatedAt: string(),
});

export const createPeopleFormInputSchema = object({
  threadId: uuid(),
  skillSlug: string().trim().min(1).max(80).optional(),
  title: string().trim().min(1).max(140),
  description: string().trim().max(500).optional(),
  submitLabel: string().trim().min(1).max(60).optional(),
  fields: array(peopleFormFieldSchema).min(1).max(16),
});

export const submitPeopleFormInputSchema = object({
  answers: peopleFormAnswersSchema,
});

const peopleFormResponseSchema = object({
  formId: uuid(),
  formUrl: url(),
  form: peopleFormSchema,
});

// ---------------------------------------------------------------------------
// Dynamic People List & Row Schemas
// ---------------------------------------------------------------------------

export const peopleListColumnTypeSchema = zEnum([
  "text",
  "badge",
  "number",
  "link",
  "signal",
  "date",
  "boolean",
]);

export const peopleListColumnSchema = object({
  key: string().min(1).max(80),
  label: string().min(1).max(120),
  type: peopleListColumnTypeSchema,
  sortable: boolean().optional(),
  visible: boolean().optional(),
});

export const peopleRecommendedActionSchema = zEnum([
  "outreach_email",
  "export_csv",
  "find_more",
  "monitor",
]);

export const peopleEmailStatusSchema = zEnum([
  "valid",
  "unverified",
  "accept_all",
  "invalid",
  "none",
]);

export const peopleRowFeedbackSchema = zEnum(["none", "liked", "disliked"]);

export const peopleRowOutreachStatusSchema = zEnum([
  "not_contacted",
  "drafted",
  "sent",
  "replied",
  "bounced",
]);

export const peopleRowEvidenceSchema = object({
  label: string().min(1).max(160),
  quote: string().max(600).optional(),
  url: url().optional(),
  observedAt: string().max(40).optional(),
});

export const peopleCellValueSchema = union([
  string(),
  number(),
  boolean(),
  array(string()),
  object({
    label: string(),
    url: url().optional(),
  }),
]).nullable();

export const peopleRowDynamicFieldsSchema = record(
  string(),
  peopleCellValueSchema,
);

export const peopleListRowSchema = object({
  id: uuid(),
  listId: uuid(),
  dedupeKey: string(),
  rank: number().int(),
  name: string(),
  role: string().nullable(),
  organization: string().nullable(),
  location: string().nullable(),
  avatarUrl: string().nullable(),
  profileUrl: string().nullable(),
  email: string().nullable(),
  emailStatus: peopleEmailStatusSchema,
  whyMatch: string().nullable(),
  whyNow: string().nullable(),
  evidence: array(peopleRowEvidenceSchema),
  fields: peopleRowDynamicFieldsSchema,
  feedback: peopleRowFeedbackSchema,
  feedbackReason: string().nullable(),
  isSelected: boolean(),
  outreachStatus: peopleRowOutreachStatusSchema,
  userNotes: string().nullable(),
  createdAt: string(),
  updatedAt: string(),
});

export const peopleListSummarySchema = object({
  id: uuid(),
  chatThreadId: uuid(),
  sourceFormId: uuid().nullable(),
  skillSlug: string().nullable(),
  title: string(),
  criteriaSummary: string().nullable(),
  columns: array(peopleListColumnSchema),
  recommendedAction: peopleRecommendedActionSchema.nullable(),
  totalCount: number().int().nonnegative(),
  likedCount: number().int().nonnegative(),
  dislikedCount: number().int().nonnegative(),
  selectedCount: number().int().nonnegative(),
  verifiedEmailCount: number().int().nonnegative(),
  createdAt: string(),
  updatedAt: string(),
});

export const peopleListDetailSchema = peopleListSummarySchema.extend({
  rows: array(peopleListRowSchema),
});

export const createPeopleListInputSchema = object({
  threadId: uuid(),
  sourceFormId: uuid().optional(),
  skillSlug: string().trim().min(1).max(80).optional(),
  title: string().trim().min(1).max(140),
  criteriaSummary: string().trim().max(1000).optional(),
  columns: array(peopleListColumnSchema).max(20),
  recommendedAction: peopleRecommendedActionSchema.optional(),
});

export const updatePeopleListInputSchema = object({
  title: string().trim().min(1).max(140).optional(),
  criteriaSummary: string().trim().max(1000).nullable().optional(),
  columns: array(peopleListColumnSchema).max(20).optional(),
  recommendedAction: peopleRecommendedActionSchema.nullable().optional(),
});

export const upsertPeopleListRowItemSchema = object({
  dedupeKey: string().trim().min(1).max(240),
  rank: number().int().min(0).optional(),
  name: string().trim().min(1).max(200),
  role: string().trim().max(200).nullable().optional(),
  organization: string().trim().max(200).nullable().optional(),
  location: string().trim().max(200).nullable().optional(),
  avatarUrl: url().nullable().optional(),
  profileUrl: url().nullable().optional(),
  email: string().trim().max(254).nullable().optional(),
  emailStatus: peopleEmailStatusSchema.optional(),
  whyMatch: string().trim().max(600).nullable().optional(),
  whyNow: string().trim().max(600).nullable().optional(),
  evidence: array(peopleRowEvidenceSchema).max(20).optional(),
  fields: peopleRowDynamicFieldsSchema.optional(),
});

export const upsertPeopleListRowsInputSchema = object({
  rows: array(upsertPeopleListRowItemSchema).min(1).max(200),
});

export const updatePeopleListRowInputSchema = object({
  feedback: peopleRowFeedbackSchema.optional(),
  feedbackReason: string().trim().max(240).nullable().optional(),
  isSelected: boolean().optional(),
  outreachStatus: peopleRowOutreachStatusSchema.optional(),
  userNotes: string().trim().max(2000).nullable().optional(),
});

export const batchSelectPeopleListRowsInputSchema = object({
  rowIds: array(uuid()).min(1).max(500),
  isSelected: boolean(),
});

const peopleListDetailResponseSchema = object({
  listId: uuid(),
  listUrl: url(),
  list: peopleListDetailSchema,
});

const formIdParamsSchema = object({
  formId: uuid(),
});

const listIdParamsSchema = object({
  listId: uuid(),
});

const listRowParamsSchema = object({
  listId: uuid(),
  rowId: uuid(),
});

const threadIdParamsSchema = object({
  threadId: uuid(),
});

// ---------------------------------------------------------------------------
// API Contract
// ---------------------------------------------------------------------------

export const peopleContract = c.router({
  createForm: {
    method: "POST",
    path: "/api/people/forms",
    headers: authHeadersSchema,
    body: createPeopleFormInputSchema,
    responses: {
      200: peopleFormResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create a dynamic people-search criteria form for a chat thread",
  },
  getForm: {
    method: "GET",
    path: "/api/people/forms/:formId",
    headers: authHeadersSchema,
    pathParams: formIdParamsSchema,
    responses: {
      200: peopleFormResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Get a dynamic people-search criteria form and its submitted answers",
  },
  submitForm: {
    method: "POST",
    path: "/api/people/forms/:formId/submit",
    headers: authHeadersSchema,
    pathParams: formIdParamsSchema,
    body: submitPeopleFormInputSchema,
    responses: {
      200: peopleFormResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Submit user answers for a dynamic people-search form",
  },
  dismissForm: {
    method: "POST",
    path: "/api/people/forms/:formId/dismiss",
    headers: authHeadersSchema,
    pathParams: formIdParamsSchema,
    body: c.noBody(),
    responses: {
      200: peopleFormResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary: "Dismiss a pending dynamic people-search form",
  },
  createList: {
    method: "POST",
    path: "/api/people/lists",
    headers: authHeadersSchema,
    body: createPeopleListInputSchema,
    responses: {
      200: peopleListDetailResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create a dynamic people list with skill-defined columns",
  },
  listThreadLists: {
    method: "GET",
    path: "/api/chats/:threadId/people-lists",
    headers: authHeadersSchema,
    pathParams: threadIdParamsSchema,
    responses: {
      200: object({
        lists: array(peopleListSummarySchema),
      }),
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "List all dynamic people lists belonging to a chat thread",
  },
  getList: {
    method: "GET",
    path: "/api/people/lists/:listId",
    headers: authHeadersSchema,
    pathParams: listIdParamsSchema,
    responses: {
      200: peopleListDetailResponseSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Get a dynamic people list including columns and all rows",
  },
  updateList: {
    method: "PATCH",
    path: "/api/people/lists/:listId",
    headers: authHeadersSchema,
    pathParams: listIdParamsSchema,
    body: updatePeopleListInputSchema,
    responses: {
      200: peopleListDetailResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Update a dynamic people list title, criteria, columns, or recommended action",
  },
  upsertRows: {
    method: "POST",
    path: "/api/people/lists/:listId/rows/upsert",
    headers: authHeadersSchema,
    pathParams: listIdParamsSchema,
    body: upsertPeopleListRowsInputSchema,
    responses: {
      200: peopleListDetailResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Upsert people rows by dedupeKey while preserving user feedback, selection, and notes",
  },
  updateRow: {
    method: "PATCH",
    path: "/api/people/lists/:listId/rows/:rowId",
    headers: authHeadersSchema,
    pathParams: listRowParamsSchema,
    body: updatePeopleListRowInputSchema,
    responses: {
      200: object({
        row: peopleListRowSchema,
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Update user feedback, selection, notes, or outreach status for a row",
  },
  batchSelectRows: {
    method: "POST",
    path: "/api/people/lists/:listId/rows/select",
    headers: authHeadersSchema,
    pathParams: listIdParamsSchema,
    body: batchSelectPeopleListRowsInputSchema,
    responses: {
      200: object({
        updatedCount: number().int().nonnegative(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Batch select or deselect rows in a dynamic people list",
  },
});

export type PeopleFormFieldType = zInfer<typeof peopleFormFieldTypeSchema>;
export type PeopleFormFieldOption = zInfer<typeof peopleFormFieldOptionSchema>;
export type PeopleFormAnswerValue = zInfer<typeof peopleFormAnswerValueSchema>;
export type PeopleFormField = zInfer<typeof peopleFormFieldSchema>;
export type PeopleFormStatus = zInfer<typeof peopleFormStatusSchema>;
export type PeopleFormAnswers = zInfer<typeof peopleFormAnswersSchema>;
export type PeopleForm = zInfer<typeof peopleFormSchema>;
export type CreatePeopleFormInput = zInfer<typeof createPeopleFormInputSchema>;
export type SubmitPeopleFormInput = zInfer<typeof submitPeopleFormInputSchema>;

export type PeopleListColumnType = zInfer<typeof peopleListColumnTypeSchema>;
export type PeopleListColumn = zInfer<typeof peopleListColumnSchema>;
export type PeopleRecommendedAction = zInfer<
  typeof peopleRecommendedActionSchema
>;
export type PeopleEmailStatus = zInfer<typeof peopleEmailStatusSchema>;
export type PeopleRowFeedback = zInfer<typeof peopleRowFeedbackSchema>;
export type PeopleRowOutreachStatus = zInfer<
  typeof peopleRowOutreachStatusSchema
>;
export type PeopleRowEvidence = zInfer<typeof peopleRowEvidenceSchema>;
export type PeopleCellValue = zInfer<typeof peopleCellValueSchema>;
export type PeopleRowDynamicFields = zInfer<
  typeof peopleRowDynamicFieldsSchema
>;
export type PeopleListRow = zInfer<typeof peopleListRowSchema>;
export type PeopleListSummary = zInfer<typeof peopleListSummarySchema>;
export type PeopleListDetail = zInfer<typeof peopleListDetailSchema>;
export type CreatePeopleListInput = zInfer<typeof createPeopleListInputSchema>;
export type UpdatePeopleListInput = zInfer<typeof updatePeopleListInputSchema>;
export type UpsertPeopleListRowItem = zInfer<
  typeof upsertPeopleListRowItemSchema
>;
export type UpsertPeopleListRowsInput = zInfer<
  typeof upsertPeopleListRowsInputSchema
>;
export type UpdatePeopleListRowInput = zInfer<
  typeof updatePeopleListRowInputSchema
>;
export type BatchSelectPeopleListRowsInput = zInfer<
  typeof batchSelectPeopleListRowsInputSchema
>;
export type PeopleContract = typeof peopleContract;
