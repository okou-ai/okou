import {
  array,
  boolean,
  email,
  iso,
  url,
  literal,
  number,
  object,
  record,
  strictObject,
  string,
  union,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { connectorSlugSchema } from "../contracts/connector-identity";

export const MCP_ELICITATION_PATH_PREFIX = "/elicitation" as const;
export const MCP_ELICITATION_MAX_URL_BYTES = 8192;
export const MCP_ELICITATION_MAX_FIELDS = 16;
export const MCP_ELICITATION_MAX_OPTIONS = 32;
export const MCP_ELICITATION_MAX_KEY_LENGTH = 64;
export const MCP_ELICITATION_MAX_SOURCE_LENGTH = 128;
export const MCP_ELICITATION_MAX_TITLE_LENGTH = 128;
export const MCP_ELICITATION_MAX_MESSAGE_LENGTH = 2000;
export const MCP_ELICITATION_MAX_DESCRIPTION_LENGTH = 512;
export const MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH = 256;
export const MCP_ELICITATION_MAX_OPTION_TITLE_LENGTH = 128;
export const MCP_ELICITATION_MAX_STRING_VALUE_LENGTH = 2000;

const stringFormats = {
  email: email(),
  uri: url(),
  date: iso.date(),
  "date-time": iso.datetime({ offset: true }),
};
const idSchema = uuid();

const RESERVED_PROPERTY_KEYS = new Set([
  "__proto__",
  "constructor",
  "prototype",
]);

const boundedNonblank = (maxLength: number) => {
  return string().trim().min(1).max(maxLength);
};

// Property names are wire identifiers; changing whitespace changes the field.
const propertyKeySchema = string()
  .max(MCP_ELICITATION_MAX_KEY_LENGTH)
  .refine(
    (key) => {
      return key.trim().length > 0 && !RESERVED_PROPERTY_KEYS.has(key);
    },
    {
      message: "Blank or reserved object property name is not allowed",
    },
  );

function stringValueLength(value: string): number {
  return [...value].length;
}

const stringValueSchema = string().refine(
  (value) => {
    return stringValueLength(value) <= MCP_ELICITATION_MAX_STRING_VALUE_LENGTH;
  },
  { message: "Elicitation string value is too long" },
);

const optionalBoundedText = (maxLength: number) => {
  return string()
    .max(maxLength)
    .transform((value) => {
      const trimmed = value.trim();
      return trimmed.length > 0 ? trimmed : undefined;
    })
    .pipe(string().min(1).max(maxLength).optional())
    .optional();
};

const baseFieldMetadataShape = {
  title: optionalBoundedText(MCP_ELICITATION_MAX_TITLE_LENGTH),
  description: optionalBoundedText(MCP_ELICITATION_MAX_DESCRIPTION_LENGTH),
};

const titledOptionSchema = object({
  const: string().min(1).max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH),
  title: boundedNonblank(MCP_ELICITATION_MAX_OPTION_TITLE_LENGTH),
}).strict();

function hasUniqueStrings(values: readonly string[]): boolean {
  return new Set(values).size === values.length;
}

const enumValuesSchema = array(
  string().min(1).max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH),
)
  .min(1)
  .max(MCP_ELICITATION_MAX_OPTIONS)
  .refine(hasUniqueStrings, "Enum option values must be unique");

const titledOptionsSchema = array(titledOptionSchema)
  .min(1)
  .max(MCP_ELICITATION_MAX_OPTIONS)
  .refine((options) => {
    return hasUniqueStrings(
      options.map((option) => {
        return option.const;
      }),
    );
  }, "Enum option values must be unique");

export const mcpElicitationStringFormatSchema = zEnum([
  "email",
  "uri",
  "date",
  "date-time",
]);

const singleSelectOneOfFieldSchema = object({
  type: literal("string"),
  ...baseFieldMetadataShape,
  oneOf: titledOptionsSchema,
  default: string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH).optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    const values = field.oneOf.map((option) => {
      return option.const;
    });
    if (field.default !== undefined && !values.includes(field.default)) {
      ctx.addIssue({
        code: "custom",
        message: "Default value must match one of the enum options",
        path: ["default"],
      });
    }
  });

const singleSelectEnumFieldSchema = object({
  type: literal("string"),
  ...baseFieldMetadataShape,
  enum: enumValuesSchema,
  enumNames: array(boundedNonblank(MCP_ELICITATION_MAX_OPTION_TITLE_LENGTH))
    .min(1)
    .max(MCP_ELICITATION_MAX_OPTIONS)
    .optional(),
  default: string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH).optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    if (
      field.enumNames !== undefined &&
      field.enumNames.length !== field.enum.length
    ) {
      ctx.addIssue({
        code: "custom",
        message: "enumNames length must match enum length",
        path: ["enumNames"],
      });
    }
    if (field.default !== undefined && !field.enum.includes(field.default)) {
      ctx.addIssue({
        code: "custom",
        message: "Default value must match one of the enum options",
        path: ["default"],
      });
    }
  });

const multiSelectItemsEnumSchema = object({
  type: literal("string"),
  enum: enumValuesSchema,
}).strict();

const multiSelectItemsAnyOfSchema = object({
  type: literal("string").optional(),
  anyOf: titledOptionsSchema,
}).strict();

const multiSelectEnumFieldSchema = object({
  type: literal("array"),
  ...baseFieldMetadataShape,
  uniqueItems: literal(true).optional(),
  minItems: number().int().min(0).max(MCP_ELICITATION_MAX_OPTIONS).optional(),
  maxItems: number().int().min(1).max(MCP_ELICITATION_MAX_OPTIONS).optional(),
  items: union([multiSelectItemsEnumSchema, multiSelectItemsAnyOfSchema]),
  default: array(string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH))
    .max(MCP_ELICITATION_MAX_OPTIONS)
    .optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    if (
      field.minItems !== undefined &&
      field.maxItems !== undefined &&
      field.minItems > field.maxItems
    ) {
      ctx.addIssue({
        code: "custom",
        message: "minItems cannot exceed maxItems",
        path: ["minItems"],
      });
    }
    const allowed =
      "enum" in field.items
        ? field.items.enum
        : field.items.anyOf.map((option) => {
            return option.const;
          });
    if (field.default !== undefined) {
      if (!hasUniqueStrings(field.default)) {
        ctx.addIssue({
          code: "custom",
          message: "Default selections must be unique",
          path: ["default"],
        });
      }
      if (
        field.default.some((value) => {
          return !allowed.includes(value);
        })
      ) {
        ctx.addIssue({
          code: "custom",
          message: "Default values must match allowed options",
          path: ["default"],
        });
      }
    }
  });

const booleanFieldSchema = object({
  type: literal("boolean"),
  ...baseFieldMetadataShape,
  default: boolean().optional(),
}).strict();

const numberFieldSchema = object({
  type: zEnum(["number", "integer"]),
  ...baseFieldMetadataShape,
  minimum: number().finite().optional(),
  maximum: number().finite().optional(),
  default: number().finite().optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    if (
      field.minimum !== undefined &&
      field.maximum !== undefined &&
      field.minimum > field.maximum
    ) {
      ctx.addIssue({
        code: "custom",
        message: "minimum cannot exceed maximum",
        path: ["minimum"],
      });
    }
    if (
      field.type === "integer" &&
      field.default !== undefined &&
      !Number.isInteger(field.default)
    ) {
      ctx.addIssue({
        code: "custom",
        message: "Default value must be an integer",
        path: ["default"],
      });
    }
    if (
      field.default !== undefined &&
      ((field.minimum !== undefined && field.default < field.minimum) ||
        (field.maximum !== undefined && field.default > field.maximum))
    ) {
      ctx.addIssue({
        code: "custom",
        message: "Default value must be within minimum and maximum bounds",
        path: ["default"],
      });
    }
  });

const plainStringFieldSchema = object({
  type: literal("string"),
  ...baseFieldMetadataShape,
  minLength: number()
    .int()
    .min(0)
    .max(MCP_ELICITATION_MAX_STRING_VALUE_LENGTH)
    .optional(),
  maxLength: number()
    .int()
    .min(1)
    .max(MCP_ELICITATION_MAX_STRING_VALUE_LENGTH)
    .optional(),
  format: mcpElicitationStringFormatSchema.optional(),
  default: stringValueSchema.optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    if (
      field.minLength !== undefined &&
      field.maxLength !== undefined &&
      field.minLength > field.maxLength
    ) {
      ctx.addIssue({
        code: "custom",
        message: "minLength cannot exceed maxLength",
        path: ["minLength"],
      });
    }
  });

export const mcpElicitationFieldSchema = union([
  singleSelectOneOfFieldSchema,
  singleSelectEnumFieldSchema,
  multiSelectEnumFieldSchema,
  booleanFieldSchema,
  numberFieldSchema,
  plainStringFieldSchema,
]);

export const mcpElicitationRequestedSchema = object({
  $schema: string().max(256).optional(),
  title: optionalBoundedText(MCP_ELICITATION_MAX_TITLE_LENGTH),
  description: optionalBoundedText(MCP_ELICITATION_MAX_DESCRIPTION_LENGTH),
  additionalProperties: boolean().optional(),
  type: literal("object"),
  properties: record(propertyKeySchema, mcpElicitationFieldSchema),
  required: array(propertyKeySchema).max(MCP_ELICITATION_MAX_FIELDS).optional(),
})
  .strict()
  .superRefine((schema, ctx) => {
    const keys = Object.keys(schema.properties);
    if (keys.length > MCP_ELICITATION_MAX_FIELDS) {
      ctx.addIssue({
        code: "custom",
        message: `requestedSchema must define at most ${MCP_ELICITATION_MAX_FIELDS} properties`,
        path: ["properties"],
      });
    }
    if (schema.required !== undefined) {
      if (!hasUniqueStrings(schema.required)) {
        ctx.addIssue({
          code: "custom",
          message: "required property names must be unique",
          path: ["required"],
        });
      }
      for (const [index, requiredKey] of schema.required.entries()) {
        if (!Object.hasOwn(schema.properties, requiredKey)) {
          ctx.addIssue({
            code: "custom",
            message: `Required property "${requiredKey}" is not defined in properties`,
            path: ["required", index],
          });
        }
      }
    }
  });

export const mcpElicitationPayloadSchema = object({
  v: literal(1),
  source: optionalBoundedText(MCP_ELICITATION_MAX_SOURCE_LENGTH),
  title: optionalBoundedText(MCP_ELICITATION_MAX_TITLE_LENGTH),
  message: boundedNonblank(MCP_ELICITATION_MAX_MESSAGE_LENGTH),
  requestedSchema: mcpElicitationRequestedSchema,
}).strict();

export const mcpElicitationActionSchema = zEnum([
  "accept",
  "decline",
  "cancel",
]);

export type McpElicitationField = zInfer<typeof mcpElicitationFieldSchema>;
export type McpElicitationRequestedSchema = zInfer<
  typeof mcpElicitationRequestedSchema
>;
export const WORKSPACE_SOURCE =
  /^(?:gmail|google-(?:gmail-mcp|workspace|drive|workspace-(?:drive|slides|docs|sheets|calendar|people)-mcp|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people))$/u;

export type McpElicitationPayload = zInfer<typeof mcpElicitationPayloadSchema>;
export type McpElicitationAction = zInfer<typeof mcpElicitationActionSchema>;
export type McpElicitationContentValue = string | number | boolean | string[];
export type McpElicitationContent = Record<string, McpElicitationContentValue>;
export type McpElicitationResult =
  | { action: "accept"; content: McpElicitationContent }
  | { action: "decline" | "cancel" };

export interface McpElicitationOption {
  readonly value: string;
  readonly label: string;
}

export function mcpElicitationFieldOptions(
  field: McpElicitationField,
): readonly McpElicitationOption[] | null {
  if (field.type === "string" && "oneOf" in field) {
    return field.oneOf.map((option) => {
      return { value: option.const, label: option.title };
    });
  }
  if (field.type === "string" && "enum" in field) {
    return field.enum.map((value, index) => {
      return { value, label: field.enumNames?.[index] ?? value };
    });
  }
  if (field.type === "array") {
    if ("enum" in field.items) {
      return field.items.enum.map((value) => {
        return { value, label: value };
      });
    }
    return field.items.anyOf.map((option) => {
      return { value: option.const, label: option.title };
    });
  }
  return null;
}

export function isSingleSelectEnumField(field: McpElicitationField): boolean {
  return field.type === "string" && ("enum" in field || "oneOf" in field);
}

export function truncateUtf16Safe(value: string, maxLength: number): string {
  if (value.length <= maxLength) {
    return value;
  }
  if (maxLength <= 0) {
    return "";
  }
  const lastCode = value.charCodeAt(maxLength - 1);
  return lastCode >= 0xd800 && lastCode <= 0xdbff
    ? value.slice(0, maxLength - 1)
    : value.slice(0, maxLength);
}

function omitUndefinedProperties<T extends Record<string, unknown>>(obj: T): T {
  return Object.fromEntries(
    Object.entries(obj).filter(([, value]) => {
      return value !== undefined;
    }),
  ) as T;
}

function normalizeElicitationField(
  field: McpElicitationField,
): McpElicitationField {
  if (field.type === "array") {
    const { uniqueItems: _uniqueItems, items, ...rest } = field;
    const normalizedItems =
      "anyOf" in items
        ? { anyOf: items.anyOf }
        : { type: items.type, enum: items.enum };
    return omitUndefinedProperties({
      ...rest,
      items: normalizedItems,
    }) as McpElicitationField;
  }
  return omitUndefinedProperties(field);
}

export function normalizeRequestedSchema(
  schema: McpElicitationRequestedSchema,
): McpElicitationRequestedSchema {
  // Strip optional top-level JSON Schema metadata ($schema, title, description,
  // additionalProperties) and redundant array schema hints to keep encoded URL
  // payloads compact and canonical.
  const properties: Record<string, McpElicitationField> = {};
  for (const [key, field] of Object.entries(schema.properties)) {
    properties[key] = normalizeElicitationField(field);
  }
  return {
    type: "object",
    properties,
    ...(schema.required && schema.required.length > 0
      ? { required: schema.required }
      : {}),
  };
}

function base64Url(binary: string): string {
  return btoa(binary)
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replaceAll("=", "");
}

export function encodeBase64UrlUtf8(text: string): string {
  const bytes = new TextEncoder().encode(text);
  return base64Url(
    Array.from(bytes, (byte) => {
      return String.fromCharCode(byte);
    }).join(""),
  );
}

export function decodeBase64UrlUtf8(encoded: string): string | null {
  if (!/^[A-Za-z0-9_-]+$/u.test(encoded)) {
    return null;
  }
  try {
    const binary = atob(encoded.replaceAll("-", "+").replaceAll("_", "/"));
    if (base64Url(binary) !== encoded) {
      return null;
    }
    const bytes = Uint8Array.from(binary, (char) => {
      return char.charCodeAt(0);
    });
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    return null;
  }
}

// Only links can request member verification. A provider's form cannot
// choose how the client submits an answer.
export const toolGrantSchema = strictObject({
  slug: connectorSlugSchema,
  toolName: string().regex(/^[A-Za-z0-9_.-]{1,128}$/u),
});
export type ToolGrant = zInfer<typeof toolGrantSchema>;

// The member callback is also the durable, plain-text receipt in Chat.
// Keep old transcripts readable when a consumed tool form is gone.
export function toolCallbackMessage(
  { slug, toolName }: ToolGrant,
  requestId: string,
  refused: boolean,
): string {
  return refused
    ? `Declined the ${slug} tool ${toolName}. Do not retry.`
    : "Do not start a new call. Resume the saved operation once with " +
        `okou mcp call --elicitation-id ${requestId} -- builtin:${slug} ${toolName}`;
}

/** Read a historical decision for display only. A receipt never authorizes a tool call. */
export function readToolCallback(message: string, requestId: string) {
  const refused = message.startsWith("Declined the ");
  if (!refused && !message.startsWith("Do not start a new call.")) {
    return;
  }
  const parts = refused
    ? /^Declined the (\S+) tool (\S+)\. Do not retry\.$/u.exec(message)
    : / -- builtin:(\S+) (\S+)$/u.exec(message);
  if (!parts) {
    return;
  }
  const target = toolGrantSchema.safeParse({
    slug: parts[1],
    toolName: parts[2],
  });
  if (
    !target.success ||
    message !== toolCallbackMessage(target.data, requestId, refused)
  ) {
    return;
  }
  return { ...target.data, refused };
}

export const elicitationActionPayloadSchema = union([
  mcpElicitationPayloadSchema,
  strictObject({
    v: literal(1),
    confirmation: literal("member"),
    grant: toolGrantSchema.optional(),
  }),
]);
type ElicitationActionPayload = zInfer<typeof elicitationActionPayloadSchema>;

export interface BuildElicitationActionUrlArgs {
  readonly origin: string;
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ElicitationActionPayload;
}

export class ElicitationUrlTooLongError extends Error {}

export function buildElicitationActionUrl(
  args: BuildElicitationActionUrlArgs,
): string {
  const parsedRequestId = idSchema.parse(args.requestId);
  const parsedThreadId = idSchema.parse(args.threadId);
  const parsedPayload = elicitationActionPayloadSchema.parse(
    "confirmation" in args.payload
      ? args.payload
      : {
          ...args.payload,
          requestedSchema: normalizeRequestedSchema(
            args.payload.requestedSchema,
          ),
        },
  );

  const encodedPayload = encodeBase64UrlUtf8(JSON.stringify(parsedPayload));
  const url = new URL(
    `${MCP_ELICITATION_PATH_PREFIX}/${parsedRequestId.toLowerCase()}`,
    args.origin,
  );
  url.searchParams.append("payload", encodedPayload);
  // Always terminate the query string with the lowercase UUID so Markdown
  // autolinking never trims trailing base64url underscore characters.
  url.searchParams.append("threadId", parsedThreadId.toLowerCase());

  const serialized = url.toString();
  const byteLength = new TextEncoder().encode(serialized).byteLength;
  if (byteLength > MCP_ELICITATION_MAX_URL_BYTES) {
    throw new ElicitationUrlTooLongError(
      `Elicitation URL exceeds the ${MCP_ELICITATION_MAX_URL_BYTES}-byte limit (${byteLength} bytes).`,
    );
  }
  return serialized;
}

export interface ParsedElicitationActionUrl {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ElicitationActionPayload;
  readonly encodedPayload: string;
}

function hasControlChars(value: string): boolean {
  for (let index = 0; index < value.length; index += 1) {
    const code = value.charCodeAt(index);
    if (code < 0x20 || code === 0x7f) {
      return true;
    }
  }
  return false;
}

export function parseElicitationActionUrlParts(
  url: URL,
  rawValue: string,
): ParsedElicitationActionUrl | null {
  const encoder = new TextEncoder();
  if (
    encoder.encode(rawValue).byteLength > MCP_ELICITATION_MAX_URL_BYTES ||
    encoder.encode(url.href).byteLength > MCP_ELICITATION_MAX_URL_BYTES ||
    rawValue.trim() !== rawValue ||
    hasControlChars(rawValue) ||
    url.hash !== "" ||
    url.username !== "" ||
    url.password !== "" ||
    url.searchParams.size !== 2 ||
    !url.pathname.startsWith(`${MCP_ELICITATION_PATH_PREFIX}/`)
  ) {
    return null;
  }

  const parsedRequestId = idSchema.safeParse(
    url.pathname.slice(MCP_ELICITATION_PATH_PREFIX.length + 1),
  );
  if (!parsedRequestId.success) {
    return null;
  }

  const rawThreadId = url.searchParams.get("threadId");
  const parsedThreadId = idSchema.safeParse(rawThreadId);
  if (!parsedThreadId.success) {
    return null;
  }

  const encodedPayload = url.searchParams.get("payload");
  if (!encodedPayload) {
    return null;
  }

  const decodedJson = decodeBase64UrlUtf8(encodedPayload);
  if (decodedJson === null) {
    return null;
  }

  let rawPayload: unknown;
  try {
    rawPayload = JSON.parse(decodedJson);
  } catch {
    return null;
  }

  const parsedPayload = elicitationActionPayloadSchema.safeParse(rawPayload);
  if (!parsedPayload.success) {
    return null;
  }

  return {
    requestId: parsedRequestId.data.toLowerCase(),
    threadId: parsedThreadId.data.toLowerCase(),
    payload: parsedPayload.data,
    encodedPayload,
  };
}

export type McpElicitationStringFormat = zInfer<
  typeof mcpElicitationStringFormatSchema
>;

export type McpElicitationFieldIssue =
  | { readonly code: "required" }
  | { readonly code: "invalid_boolean" }
  | { readonly code: "invalid_text" }
  | { readonly code: "invalid_number" }
  | { readonly code: "invalid_integer" }
  | { readonly code: "number_too_small"; readonly min: number }
  | { readonly code: "number_too_large"; readonly max: number }
  | { readonly code: "string_too_short"; readonly min: number }
  | { readonly code: "string_too_long"; readonly max: number }
  | {
      readonly code: "invalid_format";
      readonly format: McpElicitationStringFormat;
    }
  | { readonly code: "invalid_option"; readonly required: boolean }
  | { readonly code: "invalid_option_list" }
  | { readonly code: "duplicate_options" }
  | { readonly code: "too_few_options"; readonly min: number }
  | { readonly code: "select_at_least_one" }
  | { readonly code: "too_many_options"; readonly max: number };

export type ElicitationContentValidationResult =
  | { readonly valid: true; readonly content: McpElicitationContent }
  | {
      readonly valid: false;
      readonly fieldIssues: Readonly<Record<string, McpElicitationFieldIssue>>;
      readonly formError?: string;
    };

type FieldValidationOutcome =
  | { readonly kind: "ok"; readonly value: McpElicitationContentValue }
  | { readonly kind: "omit" }
  | { readonly kind: "error"; readonly issue: McpElicitationFieldIssue };

function validateNumberField(
  field: Extract<McpElicitationField, { type: "number" | "integer" }>,
  rawValue: unknown,
): FieldValidationOutcome {
  if (typeof rawValue !== "number" || !Number.isFinite(rawValue)) {
    return { kind: "error", issue: { code: "invalid_number" } };
  }
  if (field.type === "integer" && !Number.isInteger(rawValue)) {
    return { kind: "error", issue: { code: "invalid_integer" } };
  }
  if (field.minimum !== undefined && rawValue < field.minimum) {
    return {
      kind: "error",
      issue: { code: "number_too_small", min: field.minimum },
    };
  }
  if (field.maximum !== undefined && rawValue > field.maximum) {
    return {
      kind: "error",
      issue: { code: "number_too_large", max: field.maximum },
    };
  }
  return { kind: "ok", value: rawValue };
}

function validateArrayField(
  field: Extract<McpElicitationField, { type: "array" }>,
  rawValue: unknown,
  isRequired: boolean,
): FieldValidationOutcome {
  if (
    !Array.isArray(rawValue) ||
    rawValue.some((item) => {
      return typeof item !== "string";
    })
  ) {
    return { kind: "error", issue: { code: "invalid_option_list" } };
  }
  const values = rawValue as string[];
  if (!hasUniqueStrings(values)) {
    return { kind: "error", issue: { code: "duplicate_options" } };
  }
  const allowed = new Set(
    (mcpElicitationFieldOptions(field) ?? []).map((option) => {
      return option.value;
    }),
  );
  if (
    values.some((item) => {
      return !allowed.has(item);
    })
  ) {
    return {
      kind: "error",
      issue: { code: "invalid_option", required: isRequired },
    };
  }
  if (!isRequired && values.length === 0) {
    return { kind: "omit" };
  }
  if (field.minItems !== undefined && values.length < field.minItems) {
    return {
      kind: "error",
      issue: { code: "too_few_options", min: field.minItems },
    };
  }
  if (isRequired && field.minItems === undefined && values.length === 0) {
    return { kind: "error", issue: { code: "select_at_least_one" } };
  }
  if (field.maxItems !== undefined && values.length > field.maxItems) {
    return {
      kind: "error",
      issue: { code: "too_many_options", max: field.maxItems },
    };
  }
  return { kind: "ok", value: values };
}

function validatePlainStringField(
  field: zInfer<typeof plainStringFieldSchema>,
  rawValue: string,
  isRequired: boolean,
): FieldValidationOutcome {
  const length = stringValueLength(rawValue);
  if (length > MCP_ELICITATION_MAX_STRING_VALUE_LENGTH) {
    return {
      kind: "error",
      issue: {
        code: "string_too_long",
        max: MCP_ELICITATION_MAX_STRING_VALUE_LENGTH,
      },
    };
  }
  if (rawValue === "" && !isRequired) {
    return { kind: "omit" };
  }
  if (
    isRequired &&
    field.minLength === undefined &&
    rawValue.trim().length === 0
  ) {
    return { kind: "error", issue: { code: "required" } };
  }
  if (field.minLength !== undefined && length < field.minLength) {
    return {
      kind: "error",
      issue: { code: "string_too_short", min: field.minLength },
    };
  }
  if (field.maxLength !== undefined && length > field.maxLength) {
    return {
      kind: "error",
      issue: { code: "string_too_long", max: field.maxLength },
    };
  }
  if (
    field.format !== undefined &&
    !stringFormats[field.format].safeParse(rawValue).success
  ) {
    return {
      kind: "error",
      issue: { code: "invalid_format", format: field.format },
    };
  }
  return { kind: "ok", value: rawValue };
}

function validateStringOrEnumField(
  field: Extract<McpElicitationField, { type: "string" }>,
  rawValue: unknown,
  isRequired: boolean,
): FieldValidationOutcome {
  if (typeof rawValue !== "string") {
    return { kind: "error", issue: { code: "invalid_text" } };
  }
  if ("enum" in field || "oneOf" in field) {
    if (rawValue === "" && !isRequired) {
      return { kind: "omit" };
    }
    const valid = (mcpElicitationFieldOptions(field) ?? []).some((option) => {
      return option.value === rawValue;
    });
    if (!valid) {
      return {
        kind: "error",
        issue: { code: "invalid_option", required: isRequired },
      };
    }
    return { kind: "ok", value: rawValue };
  }
  return validatePlainStringField(field, rawValue, isRequired);
}

function validateSingleField(
  field: McpElicitationField,
  rawValue: unknown,
  isRequired: boolean,
): FieldValidationOutcome {
  if (rawValue === undefined) {
    return isRequired
      ? { kind: "error", issue: { code: "required" } }
      : { kind: "omit" };
  }
  if (field.type === "boolean") {
    return typeof rawValue === "boolean"
      ? { kind: "ok", value: rawValue }
      : { kind: "error", issue: { code: "invalid_boolean" } };
  }
  if (field.type === "string") {
    return validateStringOrEnumField(field, rawValue, isRequired);
  }
  if (field.type === "array") {
    return validateArrayField(field, rawValue, isRequired);
  }
  return validateNumberField(field, rawValue);
}

export function validateElicitationContent(
  schema: McpElicitationRequestedSchema,
  rawContent: Readonly<Record<string, unknown>>,
): ElicitationContentValidationResult {
  const requiredSet = new Set(schema.required ?? []);
  const fieldIssues: Record<string, McpElicitationFieldIssue> = {};
  const validated: Record<string, McpElicitationContentValue> = {};

  for (const key of Object.keys(rawContent)) {
    if (
      RESERVED_PROPERTY_KEYS.has(key) ||
      !Object.hasOwn(schema.properties, key)
    ) {
      return {
        valid: false,
        fieldIssues,
        formError: `Unexpected field "${key}"`,
      };
    }
  }

  for (const [key, field] of Object.entries(schema.properties)) {
    if (RESERVED_PROPERTY_KEYS.has(key)) {
      return {
        valid: false,
        fieldIssues,
        formError: `Unexpected field "${key}"`,
      };
    }
    const outcome = validateSingleField(
      field,
      Object.hasOwn(rawContent, key) ? rawContent[key] : undefined,
      requiredSet.has(key),
    );
    if (outcome.kind === "error") {
      fieldIssues[key] = outcome.issue;
    } else if (outcome.kind === "ok") {
      validated[key] = outcome.value;
    }
  }

  if (Object.keys(fieldIssues).length > 0) {
    return { valid: false, fieldIssues };
  }
  return { valid: true, content: validated };
}

export function initialElicitationContent(
  schema: McpElicitationRequestedSchema,
): Record<string, McpElicitationContentValue | undefined> {
  const requiredSet = new Set(schema.required ?? []);
  const initial: Record<string, McpElicitationContentValue | undefined> = {};

  for (const [key, field] of Object.entries(schema.properties)) {
    if (field.default !== undefined) {
      initial[key] = Array.isArray(field.default)
        ? [...field.default]
        : field.default;
      continue;
    }
    if (field.type === "boolean") {
      initial[key] = requiredSet.has(key) ? false : undefined;
    } else if (field.type === "array") {
      initial[key] = [];
    } else {
      initial[key] = undefined;
    }
  }
  return initial;
}

export type FormatElicitationIntentMessageArgs = McpElicitationResult & {
  readonly elicitationId: string;
  readonly title?: string;
  readonly source?: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
};

function summarizeFieldValue(
  field: McpElicitationField,
  value: McpElicitationContentValue,
): string {
  const options = mcpElicitationFieldOptions(field);
  if (options !== null) {
    const labelByValue = new Map(
      options.map((option) => {
        return [option.value, option.label];
      }),
    );
    if (Array.isArray(value)) {
      return value
        .map((item) => {
          return labelByValue.get(item) ?? item;
        })
        .join(", ");
    }
    return typeof value === "string"
      ? (labelByValue.get(value) ?? value)
      : String(value);
  }
  return Array.isArray(value) ? value.join(", ") : String(value);
}

export function formatElicitationIntentMessage(
  args: FormatElicitationIntentMessageArgs,
): string {
  const rawSubject = args.title ?? args.source ?? "form request";
  const subject = rawSubject.replace(/\s+/gu, " ").trim() || "form request";
  if (args.action !== "accept") {
    const payload = JSON.stringify({
      elicitationId: args.elicitationId,
      action: args.action,
    });
    const verb = args.action === "decline" ? "Declined" : "Canceled";
    return `${verb} "${subject}".\n\n\`\`\`json\n${payload}\n\`\`\``;
  }

  const { content } = args;
  const entries = Object.entries(content);
  const summaryParts = entries.map(([key, value]) => {
    const field = args.requestedSchema.properties[key];
    const rawDisplay = field
      ? summarizeFieldValue(field, value)
      : String(value);
    const displayValue = rawDisplay.replace(/\s+/gu, " ").trim();
    if (entries.length === 1) {
      return displayValue;
    }
    const label = (field?.title ?? key).replace(/\s+/gu, " ").trim();
    return `${label}: ${displayValue}`;
  });
  const summary = summaryParts.length > 0 ? `: ${summaryParts.join("; ")}` : "";
  const payload = JSON.stringify({
    elicitationId: args.elicitationId,
    action: "accept",
    content,
  });
  return `Submitted response for "${subject}"${summary}.\n\n\`\`\`json\n${payload}\n\`\`\``;
}
