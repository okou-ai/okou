import {
  array,
  boolean,
  iso,
  literal,
  number,
  object,
  string,
  union,
  url,
  uuid,
  enum as zEnum,
  type RefinementCtx,
  type infer as zInfer,
} from "zod";

import {
  BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_BYTES,
  BROWSER_USER_ACTION_MAX_FILES,
  BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH,
  BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
} from "../validators/browser-user-actions";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export {
  BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_BYTES,
  BROWSER_USER_ACTION_MAX_FILES,
  BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH,
  BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
} from "../validators/browser-user-actions";

const c = initContract();

export const BROWSER_USER_ACTION_MAX_FIELDS = 8;
export const BROWSER_USER_ACTION_MAX_TITLE_LENGTH = 128;
export const BROWSER_USER_ACTION_MAX_REASON_LENGTH = 512;
export const BROWSER_USER_ACTION_MAX_KEY_LENGTH = 64;
export const BROWSER_USER_ACTION_MAX_LABEL_LENGTH = 128;
export const BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH = 512;
export const BROWSER_USER_ACTION_MAX_TARGET_ID_LENGTH = 512;
export const BROWSER_USER_ACTION_MAX_OPTIONS = 32;
export const BROWSER_USER_ACTION_MAX_RADIO_MEMBERS = 16;
export const BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH = 128;
export const BROWSER_USER_ACTION_MAX_OPTION_VALUE_LENGTH = 256;
export const BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH = 128;
export const BROWSER_USER_ACTION_MAX_OBSERVED_FILE_BYTES = 1024 * 1024 * 1024;
export const BROWSER_USER_ACTION_MAX_ACCEPT_LENGTH = 512;
export const BROWSER_USER_ACTION_MAX_APPLY_BODY_BYTES = 1_500_000;

export const browserUserActionStateSchema = zEnum([
  "pending",
  "applying",
  "succeeded",
  "cancelled",
  "stale",
  "uncertain",
]);
export const browserUserActionFieldKindSchema = zEnum([
  "text",
  "username",
  "password",
  "one_time_code",
  "number",
  "range",
  "color",
  "date_time",
  "select",
  "checkbox",
  "radio",
  "file",
]);

const boundedNonblank = (maximum: number) => {
  return string().trim().min(1).max(maximum);
};
const fieldKeySchema = boundedNonblank(BROWSER_USER_ACTION_MAX_KEY_LENGTH);
const sha256HexSchema = string().regex(/^[0-9a-f]{64}$/u);
const opaqueColorSchema = string().regex(/^#[0-9a-f]{6}$/u);
const numberConstraintSchema = string().max(
  BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH,
);
const nonEmptyNumberConstraintSchema = string()
  .min(1)
  .max(BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH);
const radioIndexSchema = number()
  .int()
  .min(-1)
  .max(BROWSER_USER_ACTION_MAX_RADIO_MEMBERS - 1);
const textLengthLimitSchema = number()
  .int()
  .min(0)
  .max(BROWSER_USER_ACTION_MAX_VALUE_LENGTH);
const fileMetadataSchema = (maxSize: number) => {
  return object({
    name: string().min(1).max(BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH),
    type: string().max(BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH),
    size: number().int().min(0).max(maxSize),
  }).strict();
};

function rejectDuplicates<T, K extends keyof T>(
  items: readonly T[],
  listKey: string,
  prop: K,
  message: string,
  context: RefinementCtx,
) {
  const seen = new Set<T[K]>();
  for (const [index, item] of items.entries()) {
    if (seen.has(item[prop])) {
      context.addIssue({
        code: "custom",
        message,
        path: [listKey, index, String(prop)],
      });
    }
    seen.add(item[prop]);
  }
}

export const browserUserActionGroupedFieldKindSchema = zEnum([
  "text",
  "one_time_code",
]);

const backendNodeId = number().int().positive().safe();
const inputFieldMetadata = object({
  key: fieldKeySchema,
  label: boundedNonblank(BROWSER_USER_ACTION_MAX_LABEL_LENGTH),
  description: string()
    .trim()
    .max(BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH)
    .optional(),
  required: boolean(),
}).strict();

export const browserUserActionInputFieldCreateSchema = union([
  inputFieldMetadata.extend({
    fieldKind: browserUserActionFieldKindSchema,
    backendNodeId,
  }),
  inputFieldMetadata.extend({
    fieldKind: browserUserActionGroupedFieldKindSchema,
    backendNodeIds: array(backendNodeId)
      .min(2)
      .max(BROWSER_USER_ACTION_MAX_FIELDS),
  }),
]);

const inputCreateSchema = object({
  kind: literal("input"),
  title: boundedNonblank(BROWSER_USER_ACTION_MAX_TITLE_LENGTH),
  reason: boundedNonblank(BROWSER_USER_ACTION_MAX_REASON_LENGTH),
  callbackPrompt: boundedNonblank(
    BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH,
  ),
  pageTargetId: boundedNonblank(BROWSER_USER_ACTION_MAX_TARGET_ID_LENGTH),
  fields: array(browserUserActionInputFieldCreateSchema)
    .min(1)
    .max(BROWSER_USER_ACTION_MAX_FIELDS),
})
  .strict()
  .superRefine((value, context) => {
    rejectDuplicates(
      value.fields,
      "fields",
      "key",
      "Input field keys must be unique",
      context,
    );
    const ids = value.fields.flatMap((field) => {
      return "backendNodeIds" in field
        ? field.backendNodeIds
        : [field.backendNodeId];
    });
    if (
      ids.length > BROWSER_USER_ACTION_MAX_FIELDS ||
      new Set(ids).size !== ids.length
    ) {
      context.addIssue({
        code: "custom",
        message: `Request at most ${BROWSER_USER_ACTION_MAX_FIELDS} distinct controls`,
        path: ["fields"],
      });
    }
  });

export const browserUserActionCreateRequestSchema = inputCreateSchema;

const browserUserActionScalarValueSchema = object({
  key: fieldKeySchema,
  value: string().max(BROWSER_USER_ACTION_MAX_VALUE_LENGTH),
}).strict();
const selectOptionIndexSchema = number()
  .int()
  .min(0)
  .max(BROWSER_USER_ACTION_MAX_OPTIONS - 1);
const browserUserActionSelectValueSchema = object({
  key: fieldKeySchema,
  optionIndexes: array(selectOptionIndexSchema).max(
    BROWSER_USER_ACTION_MAX_OPTIONS,
  ),
  optionSetFingerprint: sha256HexSchema,
})
  .strict()
  .superRefine((value, context) => {
    if (new Set(value.optionIndexes).size !== value.optionIndexes.length) {
      context.addIssue({
        code: "custom",
        message: "Selected option indices must be unique",
      });
    }
  });
const browserUserActionRangeValueSchema = object({
  key: fieldKeySchema,
  observedValue: nonEmptyNumberConstraintSchema,
  observedMin: numberConstraintSchema.optional(),
  observedMax: numberConstraintSchema.optional(),
  observedStep: numberConstraintSchema.optional(),
  value: nonEmptyNumberConstraintSchema,
}).strict();
const browserUserActionColorValueSchema = object({
  key: fieldKeySchema,
  observedColor: opaqueColorSchema,
  value: opaqueColorSchema,
}).strict();
const browserUserActionCheckboxValueSchema = object({
  key: fieldKeySchema,
  checked: boolean(),
  observedChecked: boolean(),
}).strict();
const browserUserActionRadioValueSchema = object({
  key: fieldKeySchema,
  memberIndex: radioIndexSchema,
  observedSelectedIndex: radioIndexSchema,
  groupFingerprint: sha256HexSchema,
}).strict();
const browserUserActionFileValueSchema = object({
  key: fieldKeySchema,
  observedFingerprint: sha256HexSchema,
  operation: zEnum(["keep", "replace", "clear"]),
  files: array(fileMetadataSchema(BROWSER_USER_ACTION_MAX_FILE_BYTES)).max(
    BROWSER_USER_ACTION_MAX_FILES,
  ),
})
  .strict()
  .superRefine((value, context) => {
    if ((value.operation === "replace") !== value.files.length > 0) {
      context.addIssue({ code: "custom", message: "Invalid file selection" });
    }
    if (
      value.files.reduce((sum, file) => {
        return sum + file.size;
      }, 0) > BROWSER_USER_ACTION_MAX_FILE_BYTES
    ) {
      context.addIssue({
        code: "custom",
        message: "File selection exceeds limit",
      });
    }
  });
export const browserUserActionSubmittedValueSchema = union([
  browserUserActionScalarValueSchema,
  browserUserActionRangeValueSchema,
  browserUserActionColorValueSchema,
  browserUserActionSelectValueSchema,
  browserUserActionCheckboxValueSchema,
  browserUserActionRadioValueSchema,
  browserUserActionFileValueSchema,
]);

export const browserUserActionApplyRequestSchema = object({
  values: array(browserUserActionSubmittedValueSchema).max(
    BROWSER_USER_ACTION_MAX_FIELDS,
  ),
})
  .strict()
  .superRefine((value, context) => {
    rejectDuplicates(
      value.values,
      "values",
      "key",
      "Submitted value keys must be unique",
      context,
    );
  });

export const browserUserActionDisplayFieldSchema = object({
  key: fieldKeySchema,
  label: boundedNonblank(BROWSER_USER_ACTION_MAX_LABEL_LENGTH),
  description: string()
    .max(BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH)
    .optional(),
  fieldKind: browserUserActionFieldKindSchema,
  required: boolean(),
  control: object({
    tagName: zEnum(["INPUT", "TEXTAREA", "SELECT"]),
    inputType: zEnum([
      "textarea",
      "text",
      "search",
      "email",
      "tel",
      "url",
      "password",
      "number",
      "range",
      "color",
      "date",
      "time",
      "datetime-local",
      "month",
      "week",
      "select-one",
      "select-multiple",
      "checkbox",
      "radio",
      "file",
    ]),
    siteRequired: boolean().optional(),
    accept: string().max(BROWSER_USER_ACTION_MAX_ACCEPT_LENGTH).optional(),
    fileSetFingerprint: sha256HexSchema.optional(),
    files: array(
      fileMetadataSchema(BROWSER_USER_ACTION_MAX_OBSERVED_FILE_BYTES),
    )
      .max(BROWSER_USER_ACTION_MAX_FILES)
      .optional(),
    checked: boolean().optional(),
    radioGroupFingerprint: sha256HexSchema.optional(),
    radioOptions: array(
      object({
        index: number()
          .int()
          .min(0)
          .max(BROWSER_USER_ACTION_MAX_RADIO_MEMBERS - 1),
        label: string().min(1).max(BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH),
        disabled: boolean(),
        selected: boolean(),
      }).strict(),
    )
      .min(1)
      .max(BROWSER_USER_ACTION_MAX_RADIO_MEMBERS)
      .optional(),
    multiple: boolean().optional(),
    optionSetFingerprint: sha256HexSchema.optional(),
    options: array(
      object({
        index: selectOptionIndexSchema,
        label: string().max(BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH),
        disabled: boolean(),
        selected: boolean(),
        empty: boolean(),
      }).strict(),
    )
      .max(BROWSER_USER_ACTION_MAX_OPTIONS)
      .optional(),
    minLength: textLengthLimitSchema.optional(),
    maxLength: textLengthLimitSchema.optional(),
    pattern: string().max(512).optional(),
    rangeValue: nonEmptyNumberConstraintSchema.optional(),
    rangeStepBase: nonEmptyNumberConstraintSchema.optional(),
    colorValue: opaqueColorSchema.optional(),
    colorMode: literal("opaque-srgb").optional(),
    min: numberConstraintSchema.optional(),
    max: numberConstraintSchema.optional(),
    step: numberConstraintSchema.optional(),
  }).strict(),
}).strict();

const callbackIdentitySchema = object({
  clientEventId: uuid(),
  chatThreadSortEventId: uuid(),
}).strict();

const callbackIdsSchema = object({
  success: callbackIdentitySchema,
  cancellation: callbackIdentitySchema,
}).strict();

const responseBaseSchema = object({
  requestToken: string().min(1),
  state: browserUserActionStateSchema,
  completedAt: iso.datetime().nullable(),
  threadId: uuid(),
  callbackIds: callbackIdsSchema,
  callbackDelivered: boolean().optional(),
});

export const browserUserActionResponseSchema = responseBaseSchema
  .extend({
    kind: literal("input"),
    // Historical requests remain readable without a task explanation.
    title: boundedNonblank(BROWSER_USER_ACTION_MAX_TITLE_LENGTH).optional(),
    reason: boundedNonblank(BROWSER_USER_ACTION_MAX_REASON_LENGTH).optional(),
    siteOrigin: url(),
    fields: array(browserUserActionDisplayFieldSchema)
      .min(1)
      .max(BROWSER_USER_ACTION_MAX_FIELDS),
  })
  .strict();

export const browserUserActionCreateResponseSchema = object({
  actionUrl: url(),
  action: browserUserActionResponseSchema,
}).strict();

const requestTokenParamsSchema = object({
  requestToken: string().min(1).max(512),
}).strict();
const browserFileUploadPrepareSchema = object({
  key: fieldKeySchema,
  index: number()
    .int()
    .min(0)
    .max(BROWSER_USER_ACTION_MAX_FILES - 1),
  size: number().int().min(0).max(BROWSER_USER_ACTION_MAX_FILE_BYTES),
}).strict();
const emptyBodySchema = object({}).strict();
const commonErrors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  410: apiErrorSchema,
  502: apiErrorSchema,
  503: apiErrorSchema,
} as const;

export const browserUserActionsContract = c.router({
  create: {
    method: "POST",
    path: "/api/browser/user-actions",
    headers: authHeadersSchema,
    body: browserUserActionCreateRequestSchema,
    responses: { 201: browserUserActionCreateResponseSchema, ...commonErrors },
    summary: "Create an exact Browser input request",
  },
  get: {
    method: "GET",
    path: "/api/browser/user-actions/:requestToken",
    headers: authHeadersSchema,
    pathParams: requestTokenParamsSchema,
    responses: { 200: browserUserActionResponseSchema, ...commonErrors },
    summary: "Read a Browser user-action request",
  },
  preflight: {
    method: "POST",
    path: "/api/browser/user-actions/:requestToken/preflight",
    headers: authHeadersSchema,
    pathParams: requestTokenParamsSchema,
    body: emptyBodySchema,
    responses: { 200: browserUserActionResponseSchema, ...commonErrors },
    summary: "Check an exact Browser input target before form entry",
  },
  prepareFileUpload: {
    method: "POST",
    path: "/api/browser/user-actions/:requestToken/files/prepare",
    headers: authHeadersSchema,
    pathParams: requestTokenParamsSchema,
    body: browserFileUploadPrepareSchema,
    responses: {
      200: object({
        uploadUrl: url(),
      }).strict(),
      ...commonErrors,
    },
    summary: "Prepare a temporary direct upload for a Browser file input",
  },
  apply: {
    method: "POST",
    path: "/api/browser/user-actions/:requestToken/apply",
    headers: authHeadersSchema,
    pathParams: requestTokenParamsSchema,
    body: browserUserActionApplyRequestSchema,
    responses: { 200: browserUserActionResponseSchema, ...commonErrors },
    summary: "Apply user-provided values to exact Browser controls",
  },
  cancel: {
    method: "POST",
    path: "/api/browser/user-actions/:requestToken/cancel",
    headers: authHeadersSchema,
    pathParams: requestTokenParamsSchema,
    body: emptyBodySchema,
    responses: { 200: browserUserActionResponseSchema, ...commonErrors },
    summary: "Cancel a pending Browser user-action request",
  },
});

export type BrowserUserActionState = zInfer<
  typeof browserUserActionStateSchema
>;
export type BrowserUserActionFieldKind = zInfer<
  typeof browserUserActionFieldKindSchema
>;
export type BrowserUserActionCreateRequest = zInfer<
  typeof browserUserActionCreateRequestSchema
>;
export type BrowserUserActionApplyRequest = zInfer<
  typeof browserUserActionApplyRequestSchema
>;
export type BrowserUserActionPrepareFileUploadRequest = zInfer<
  typeof browserFileUploadPrepareSchema
>;
export type BrowserUserActionResponse = zInfer<
  typeof browserUserActionResponseSchema
>;
export type BrowserUserActionsContract = typeof browserUserActionsContract;
