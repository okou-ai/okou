import {
  array,
  boolean,
  literal,
  looseObject,
  number,
  object,
  string,
  union,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import {
  BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH,
  BROWSER_USER_ACTION_MAX_FIELDS,
  BROWSER_USER_ACTION_MAX_KEY_LENGTH,
  BROWSER_USER_ACTION_MAX_LABEL_LENGTH,
  BROWSER_USER_ACTION_MAX_RADIO_MEMBERS,
  BROWSER_USER_ACTION_MAX_REASON_LENGTH,
  BROWSER_USER_ACTION_MAX_TARGET_ID_LENGTH,
  BROWSER_USER_ACTION_MAX_TITLE_LENGTH,
  browserUserActionFieldKindSchema,
  browserUserActionGroupedFieldKindSchema,
  type BrowserUserActionFieldKind,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import {
  browserWindowContextSchema,
  type BrowserWindowContext,
} from "@okouai/api-contracts/contracts/browser";

export interface BrowserUserActionCallbackIdentity {
  readonly clientEventId: string;
  readonly chatThreadSortEventId: string;
}

export interface BrowserUserActionCallbackIds {
  readonly success: BrowserUserActionCallbackIdentity;
  readonly cancellation: BrowserUserActionCallbackIdentity;
}

interface BrowserUserActionInputNode {
  readonly backendNodeId: number;
  readonly fingerprint: {
    readonly tagName: "INPUT" | "TEXTAREA" | "SELECT";
    readonly inputType: string;
  };
}

export type BrowserUserActionInputField = {
  readonly key: string;
  readonly label: string;
  readonly description?: string;
  readonly required: boolean;
} & (
  | (BrowserUserActionInputNode & {
      readonly fieldKind: BrowserUserActionFieldKind;
      readonly radioMemberNodeIds?: readonly number[];
    })
  | {
      readonly fieldKind: zInfer<
        typeof browserUserActionGroupedFieldKindSchema
      >;
      readonly targets: readonly BrowserUserActionInputNode[];
    }
);

export interface BrowserUserActionInputTarget {
  readonly window: BrowserWindowContext;
  readonly pageTargetId: string;
  readonly documentLoaderId: string;
  readonly siteOrigin: string;
  readonly pageUrlHash: string;
  readonly fields: readonly BrowserUserActionInputField[];
}

export interface BrowserUserActionPayload {
  readonly version: 1;
  readonly kind: "input";
  /** Earlier requests did not store a task explanation. New writes require it. */
  readonly title?: string;
  readonly reason?: string;
  readonly callbackIds: BrowserUserActionCallbackIds;
  readonly target: BrowserUserActionInputTarget;
}

const SUPPORTED_INPUT_TYPES: Record<
  BrowserUserActionFieldKind,
  readonly string[]
> = {
  text: ["text", "email", "tel", "url", "search"],
  username: ["text", "email", "tel"],
  password: ["password"],
  one_time_code: ["text", "tel", "number"],
  number: ["number"],
  range: ["range"],
  color: ["color"],
  date_time: ["date", "time", "datetime-local", "month", "week"],
  checkbox: ["checkbox"],
  radio: ["radio"],
  file: ["file"],
  select: [],
};

export function browserUserActionFieldSupportsTarget(
  fieldKind: BrowserUserActionFieldKind,
  fingerprint: BrowserUserActionInputNode["fingerprint"],
): boolean {
  if (fingerprint.tagName === "TEXTAREA") {
    return fieldKind === "text" && fingerprint.inputType === "textarea";
  }
  if (fingerprint.tagName === "SELECT") {
    return (
      fieldKind === "select" &&
      ["select-one", "select-multiple"].includes(fingerprint.inputType)
    );
  }
  return SUPPORTED_INPUT_TYPES[fieldKind].includes(fingerprint.inputType);
}

export function browserUserActionGroupSupportsTarget(
  fieldKind: zInfer<typeof browserUserActionGroupedFieldKindSchema>,
  fingerprint: BrowserUserActionInputNode["fingerprint"],
): boolean {
  return (
    fingerprint.tagName === "INPUT" &&
    browserUserActionFieldSupportsTarget(fieldKind, fingerprint) &&
    !["email", "url"].includes(fingerprint.inputType)
  );
}

function isHttpOrigin(value: string): boolean {
  try {
    const parsed = new URL(value);
    return (
      (parsed.protocol === "http:" || parsed.protocol === "https:") &&
      value === parsed.origin
    );
  } catch {
    return false;
  }
}

const nonblankBounded = (maximum: number) => {
  return string()
    .min(1)
    .max(maximum)
    .refine((value) => {
      return value.trim().length > 0;
    });
};

const callbackIdentitySchema = object({
  clientEventId: uuid(),
  chatThreadSortEventId: uuid(),
}).strict();

const callbackIdsSchema = object({
  success: callbackIdentitySchema,
  cancellation: callbackIdentitySchema,
}).strict();

const fieldMetadata = object({
  key: string().min(1).max(BROWSER_USER_ACTION_MAX_KEY_LENGTH),
  label: string().min(1).max(BROWSER_USER_ACTION_MAX_LABEL_LENGTH),
  description: string()
    .max(BROWSER_USER_ACTION_MAX_DESCRIPTION_LENGTH)
    .optional(),
  required: boolean(),
}).strict();

const inputNodeSchema = object({
  backendNodeId: number().int().positive().safe(),
  fingerprint: object({
    tagName: zEnum(["INPUT", "TEXTAREA", "SELECT"]),
    inputType: string().max(64),
  }).strict(),
}).strict();

const singleFieldSchema = fieldMetadata
  .extend({
    ...inputNodeSchema.shape,
    fieldKind: browserUserActionFieldKindSchema,
    radioMemberNodeIds: array(number().int().positive().safe())
      .min(1)
      .max(BROWSER_USER_ACTION_MAX_RADIO_MEMBERS)
      .optional(),
  })
  .refine((field) => {
    if (
      !browserUserActionFieldSupportsTarget(field.fieldKind, field.fingerprint)
    ) {
      return false;
    }
    if (field.fieldKind !== "radio") {
      return field.radioMemberNodeIds === undefined;
    }
    const ids = field.radioMemberNodeIds;
    return (
      ids !== undefined &&
      ids.includes(field.backendNodeId) &&
      new Set(ids).size === ids.length
    );
  });

const groupedFieldSchema = fieldMetadata
  .extend({
    fieldKind: browserUserActionGroupedFieldKindSchema,
    targets: array(inputNodeSchema).min(2).max(BROWSER_USER_ACTION_MAX_FIELDS),
  })
  .refine((field) => {
    return field.targets.every((target) => {
      return browserUserActionGroupSupportsTarget(
        field.fieldKind,
        target.fingerprint,
      );
    });
  });

const inputTargetSchema = object({
  window: browserWindowContextSchema,
  pageTargetId: string().min(1).max(BROWSER_USER_ACTION_MAX_TARGET_ID_LENGTH),
  documentLoaderId: string()
    .min(1)
    .max(BROWSER_USER_ACTION_MAX_TARGET_ID_LENGTH),
  siteOrigin: string().refine(isHttpOrigin),
  pageUrlHash: string().regex(/^[0-9a-f]{64}$/u),
  fields: array(union([singleFieldSchema, groupedFieldSchema]))
    .min(1)
    .max(BROWSER_USER_ACTION_MAX_FIELDS)
    .refine((fields) => {
      const keys = fields.map((field) => {
        return field.key;
      });
      const ids = fields.flatMap((field) => {
        return "targets" in field
          ? field.targets.map((target) => {
              return target.backendNodeId;
            })
          : [field.backendNodeId];
      });
      return (
        ids.length <= BROWSER_USER_ACTION_MAX_FIELDS &&
        new Set(keys).size === keys.length &&
        new Set(ids).size === ids.length
      );
    }),
}).strict();

const payloadSchema = object({
  version: literal(1),
  kind: literal("input"),
  title: nonblankBounded(BROWSER_USER_ACTION_MAX_TITLE_LENGTH).optional(),
  reason: nonblankBounded(BROWSER_USER_ACTION_MAX_REASON_LENGTH).optional(),
  callbackIds: callbackIdsSchema,
  target: inputTargetSchema,
})
  .strict()
  .refine((payload) => {
    return (payload.title === undefined) === (payload.reason === undefined);
  });

const versionEnvelopeSchema = looseObject({ version: literal(1) });
const callbackEnvelopeSchema = looseObject({ callbackIds: callbackIdsSchema });

/** Reject unknown versions and unsafe shapes instead of guessing at old data. */
export function parseBrowserUserActionPayload(
  value: unknown,
): BrowserUserActionPayload {
  if (!versionEnvelopeSchema.safeParse(value).success) {
    throw new Error("Unsupported Browser user-action payload version");
  }
  if (!callbackEnvelopeSchema.safeParse(value).success) {
    throw new Error("Invalid Browser user-action callback identities");
  }
  const parsed = payloadSchema.safeParse(value);
  if (!parsed.success) {
    throw new Error("Invalid Browser user-action payload");
  }
  return parsed.data;
}
