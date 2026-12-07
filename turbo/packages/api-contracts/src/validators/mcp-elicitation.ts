import {
  array,
  boolean,
  discriminatedUnion,
  literal,
  number,
  object,
  record,
  string,
  union,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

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

const BASE64URL_ALPHABET =
  "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
const BASE64URL_LOOKUP = new Int16Array(128).fill(-1);
for (let index = 0; index < BASE64URL_ALPHABET.length; index += 1) {
  BASE64URL_LOOKUP[BASE64URL_ALPHABET.charCodeAt(index)] = index;
}

const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/u;
const DATE_PATTERN = /^(\d{4})-(\d{2})-(\d{2})$/u;
const DATE_TIME_PATTERN =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.\d{1,9})?)?(?:Z|([+-])(\d{2}):(\d{2}))$/u;
const LOWERCASE_UUID_SCHEMA = uuid();

const RESERVED_PROPERTY_KEYS = new Set([
  "__proto__",
  "constructor",
  "prototype",
]);

const boundedNonblank = (maxLength: number) => {
  return string().trim().min(1).max(maxLength);
};

const propertyKeySchema = boundedNonblank(
  MCP_ELICITATION_MAX_KEY_LENGTH,
).refine(
  (key) => {
    return !RESERVED_PROPERTY_KEYS.has(key);
  },
  { message: "Reserved object property name is not allowed" },
);

const optionalBoundedText = (maxLength: number) => {
  return string()
    .max(maxLength)
    .transform((value) => {
      const trimmed = value.trim();
      return trimmed.length > 0 ? trimmed : undefined;
    })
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

export const mcpElicitationStringFormatSchema = zEnum([
  "email",
  "uri",
  "date",
  "date-time",
]);

const singleSelectOneOfFieldSchema = object({
  type: literal("string"),
  ...baseFieldMetadataShape,
  oneOf: array(titledOptionSchema).min(1).max(MCP_ELICITATION_MAX_OPTIONS),
  default: string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH).optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    const values = field.oneOf.map((option) => {
      return option.const;
    });
    if (!hasUniqueStrings(values)) {
      ctx.addIssue({
        code: "custom",
        message: "Enum option values must be unique",
        path: ["oneOf"],
      });
    }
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
  enum: array(string().min(1).max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH))
    .min(1)
    .max(MCP_ELICITATION_MAX_OPTIONS),
  enumNames: array(boundedNonblank(MCP_ELICITATION_MAX_OPTION_TITLE_LENGTH))
    .min(1)
    .max(MCP_ELICITATION_MAX_OPTIONS)
    .optional(),
  default: string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH).optional(),
})
  .strict()
  .superRefine((field, ctx) => {
    if (!hasUniqueStrings(field.enum)) {
      ctx.addIssue({
        code: "custom",
        message: "Enum option values must be unique",
        path: ["enum"],
      });
    }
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
  enum: array(string().min(1).max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH))
    .min(1)
    .max(MCP_ELICITATION_MAX_OPTIONS),
})
  .strict()
  .superRefine((items, ctx) => {
    if (!hasUniqueStrings(items.enum)) {
      ctx.addIssue({
        code: "custom",
        message: "Enum option values must be unique",
        path: ["enum"],
      });
    }
  });

const multiSelectItemsAnyOfSchema = object({
  type: literal("string").optional(),
  anyOf: array(titledOptionSchema).min(1).max(MCP_ELICITATION_MAX_OPTIONS),
})
  .strict()
  .superRefine((items, ctx) => {
    const values = items.anyOf.map((option) => {
      return option.const;
    });
    if (!hasUniqueStrings(values)) {
      ctx.addIssue({
        code: "custom",
        message: "Enum option values must be unique",
        path: ["anyOf"],
      });
    }
  });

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
  default: string().max(MCP_ELICITATION_MAX_STRING_VALUE_LENGTH).optional(),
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

export const mcpElicitationContentValueSchema = union([
  string().max(MCP_ELICITATION_MAX_STRING_VALUE_LENGTH),
  number().finite(),
  boolean(),
  array(string().max(MCP_ELICITATION_MAX_OPTION_VALUE_LENGTH)).max(
    MCP_ELICITATION_MAX_OPTIONS,
  ),
]);

export const mcpElicitationContentSchema = record(
  propertyKeySchema,
  mcpElicitationContentValueSchema,
);

export const mcpElicitationResultSchema = discriminatedUnion("action", [
  object({
    action: literal("accept"),
    content: mcpElicitationContentSchema,
  }).strict(),
  object({
    action: literal("decline"),
  }).strict(),
  object({
    action: literal("cancel"),
  }).strict(),
]);

export type McpElicitationField = zInfer<typeof mcpElicitationFieldSchema>;
export type McpElicitationRequestedSchema = zInfer<
  typeof mcpElicitationRequestedSchema
>;
export type McpElicitationPayload = zInfer<typeof mcpElicitationPayloadSchema>;
export type McpElicitationAction = zInfer<typeof mcpElicitationActionSchema>;
export type McpElicitationContentValue = zInfer<
  typeof mcpElicitationContentValueSchema
>;
export type McpElicitationContent = zInfer<typeof mcpElicitationContentSchema>;
export type McpElicitationResult = zInfer<typeof mcpElicitationResultSchema>;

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

export function encodeBase64UrlUtf8(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let output = "";
  let index = 0;

  while (index + 2 < bytes.length) {
    const chunk =
      ((bytes[index] ?? 0) << 16) |
      ((bytes[index + 1] ?? 0) << 8) |
      (bytes[index + 2] ?? 0);
    output +=
      BASE64URL_ALPHABET.charAt((chunk >> 18) & 0x3f) +
      BASE64URL_ALPHABET.charAt((chunk >> 12) & 0x3f) +
      BASE64URL_ALPHABET.charAt((chunk >> 6) & 0x3f) +
      BASE64URL_ALPHABET.charAt(chunk & 0x3f);
    index += 3;
  }

  const remaining = bytes.length - index;
  if (remaining === 1) {
    const byte0 = bytes[index] ?? 0;
    output +=
      BASE64URL_ALPHABET.charAt((byte0 >> 2) & 0x3f) +
      BASE64URL_ALPHABET.charAt((byte0 << 4) & 0x3f);
  } else if (remaining === 2) {
    const byte0 = bytes[index] ?? 0;
    const byte1 = bytes[index + 1] ?? 0;
    output +=
      BASE64URL_ALPHABET.charAt((byte0 >> 2) & 0x3f) +
      BASE64URL_ALPHABET.charAt(((byte0 << 4) | (byte1 >> 4)) & 0x3f) +
      BASE64URL_ALPHABET.charAt((byte1 << 2) & 0x3f);
  }

  return output;
}

export function decodeBase64UrlUtf8(encoded: string): string | null {
  if (encoded.length === 0 || encoded.length % 4 === 1) {
    return null;
  }

  const outLength = Math.floor((encoded.length * 3) / 4);
  const bytes = new Uint8Array(outLength);
  let byteOffset = 0;
  let index = 0;

  const sextet = (charIndex: number): number => {
    const code = encoded.charCodeAt(charIndex);
    if (code >= 128) {
      return -1;
    }
    return BASE64URL_LOOKUP[code] ?? -1;
  };

  while (index + 3 < encoded.length) {
    const a = sextet(index);
    const b = sextet(index + 1);
    const c = sextet(index + 2);
    const d = sextet(index + 3);
    if (a < 0 || b < 0 || c < 0 || d < 0) {
      return null;
    }
    const chunk = (a << 18) | (b << 12) | (c << 6) | d;
    bytes[byteOffset] = (chunk >> 16) & 0xff;
    bytes[byteOffset + 1] = (chunk >> 8) & 0xff;
    bytes[byteOffset + 2] = chunk & 0xff;
    byteOffset += 3;
    index += 4;
  }

  const remaining = encoded.length - index;
  if (remaining === 2) {
    const a = sextet(index);
    const b = sextet(index + 1);
    // Reject non-canonical trailing padding bits.
    if (a < 0 || b < 0 || (b & 0x0f) !== 0) {
      return null;
    }
    bytes[byteOffset] = (a << 2) | (b >> 4);
  } else if (remaining === 3) {
    const a = sextet(index);
    const b = sextet(index + 1);
    const c = sextet(index + 2);
    if (a < 0 || b < 0 || c < 0 || (c & 0x03) !== 0) {
      return null;
    }
    bytes[byteOffset] = (a << 2) | (b >> 4);
    bytes[byteOffset + 1] = ((b & 0x0f) << 4) | (c >> 2);
  }

  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    return null;
  }
}

export interface BuildElicitationActionUrlArgs {
  readonly origin: string;
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
}

export function buildElicitationActionUrl(
  args: BuildElicitationActionUrlArgs,
): string {
  const parsedRequestId = LOWERCASE_UUID_SCHEMA.parse(args.requestId);
  const parsedThreadId = LOWERCASE_UUID_SCHEMA.parse(args.threadId);
  const parsedPayload = mcpElicitationPayloadSchema.parse({
    ...args.payload,
    requestedSchema: normalizeRequestedSchema(args.payload.requestedSchema),
  });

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
    throw new Error(
      `Elicitation URL exceeds the ${MCP_ELICITATION_MAX_URL_BYTES}-byte limit (${byteLength} bytes).`,
    );
  }
  return serialized;
}

export interface ParsedElicitationActionUrl {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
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
    url.password !== ""
  ) {
    return null;
  }

  const pathMatch = url.pathname.match(/^\/elicitation\/([^/]+)$/u);
  const rawRequestId = pathMatch?.[1];
  if (!rawRequestId) {
    return null;
  }
  const parsedRequestId = LOWERCASE_UUID_SCHEMA.safeParse(rawRequestId);
  if (!parsedRequestId.success) {
    return null;
  }

  const keys = [...url.searchParams.keys()];
  if (
    keys.length !== 2 ||
    url.searchParams.getAll("payload").length !== 1 ||
    url.searchParams.getAll("threadId").length !== 1
  ) {
    return null;
  }

  const rawThreadId = url.searchParams.get("threadId");
  const parsedThreadId = LOWERCASE_UUID_SCHEMA.safeParse(rawThreadId);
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

  const parsedPayload = mcpElicitationPayloadSchema.safeParse(rawPayload);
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

function isValidCalendarDate(
  year: number,
  month: number,
  day: number,
): boolean {
  if (month < 1 || month > 12 || day < 1 || day > 31) {
    return false;
  }
  const date = new Date(Date.UTC(year, month - 1, day));
  return (
    date.getUTCFullYear() === year &&
    date.getUTCMonth() === month - 1 &&
    date.getUTCDate() === day
  );
}

function isValidStringFormat(
  format: zInfer<typeof mcpElicitationStringFormatSchema>,
  value: string,
): boolean {
  if (format === "email") {
    return EMAIL_PATTERN.test(value);
  }
  if (format === "uri") {
    if (!URL.canParse(value)) {
      return false;
    }
    const parsed = new URL(value);
    return parsed.protocol === "http:" || parsed.protocol === "https:";
  }
  if (format === "date") {
    const match = DATE_PATTERN.exec(value);
    if (!match) {
      return false;
    }
    return isValidCalendarDate(
      Number(match[1]),
      Number(match[2]),
      Number(match[3]),
    );
  }
  const match = DATE_TIME_PATTERN.exec(value);
  if (!match) {
    return false;
  }
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = match[6] === undefined ? 0 : Number(match[6]);
  const tzHour = match[8] === undefined ? 0 : Number(match[8]);
  const tzMinute = match[9] === undefined ? 0 : Number(match[9]);
  return (
    isValidCalendarDate(Number(match[1]), Number(match[2]), Number(match[3])) &&
    hour <= 23 &&
    minute <= 59 &&
    second <= 59 &&
    tzHour <= 23 &&
    tzMinute <= 59
  );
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
  | { readonly code: "number_too_small"; readonly minimum: number }
  | { readonly code: "number_too_large"; readonly maximum: number }
  | { readonly code: "string_too_short"; readonly minLength: number }
  | { readonly code: "string_too_long"; readonly maxLength: number }
  | {
      readonly code: "invalid_format";
      readonly format: McpElicitationStringFormat;
    }
  | { readonly code: "invalid_option"; readonly required: boolean }
  | { readonly code: "invalid_option_list" }
  | { readonly code: "duplicate_options" }
  | { readonly code: "too_few_options"; readonly minItems: number }
  | { readonly code: "select_at_least_one" }
  | { readonly code: "too_many_options"; readonly maxItems: number };

function formatElicitationFieldIssue(issue: McpElicitationFieldIssue): string {
  switch (issue.code) {
    case "required": {
      return "This field is required";
    }
    case "invalid_boolean": {
      return "Must be a boolean";
    }
    case "invalid_text": {
      return "Must be text";
    }
    case "invalid_number": {
      return "Must be a valid number";
    }
    case "invalid_integer": {
      return "Must be a whole number";
    }
    case "number_too_small": {
      return `Must be at least ${issue.minimum}`;
    }
    case "number_too_large": {
      return `Must be at most ${issue.maximum}`;
    }
    case "string_too_short": {
      return `Must be at least ${issue.minLength} characters`;
    }
    case "string_too_long": {
      return `Must be at most ${issue.maxLength} characters`;
    }
    case "invalid_format": {
      return `Must be a valid ${issue.format}`;
    }
    case "invalid_option": {
      return issue.required ? "Select a valid option" : "Invalid option";
    }
    case "invalid_option_list": {
      return "Must be a list of options";
    }
    case "duplicate_options": {
      return "Selections must be unique";
    }
    case "too_few_options": {
      return `Select at least ${issue.minItems}`;
    }
    case "select_at_least_one": {
      return "Select at least one option";
    }
    case "too_many_options": {
      return `Select at most ${issue.maxItems}`;
    }
  }
}

export type ElicitationContentValidationResult =
  | { readonly valid: true; readonly content: McpElicitationContent }
  | {
      readonly valid: false;
      readonly fieldErrors: Readonly<Record<string, string>>;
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
      issue: { code: "number_too_small", minimum: field.minimum },
    };
  }
  if (field.maximum !== undefined && rawValue > field.maximum) {
    return {
      kind: "error",
      issue: { code: "number_too_large", maximum: field.maximum },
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
      issue: { code: "too_few_options", minItems: field.minItems },
    };
  }
  if (isRequired && field.minItems === undefined && values.length === 0) {
    return { kind: "error", issue: { code: "select_at_least_one" } };
  }
  if (field.maxItems !== undefined && values.length > field.maxItems) {
    return {
      kind: "error",
      issue: { code: "too_many_options", maxItems: field.maxItems },
    };
  }
  return { kind: "ok", value: values };
}

function validatePlainStringField(
  field: zInfer<typeof plainStringFieldSchema>,
  rawValue: string,
  isRequired: boolean,
): FieldValidationOutcome {
  if (rawValue.length > MCP_ELICITATION_MAX_STRING_VALUE_LENGTH) {
    return {
      kind: "error",
      issue: {
        code: "string_too_long",
        maxLength: MCP_ELICITATION_MAX_STRING_VALUE_LENGTH,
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
  if (field.minLength !== undefined && rawValue.length < field.minLength) {
    return {
      kind: "error",
      issue: { code: "string_too_short", minLength: field.minLength },
    };
  }
  if (field.maxLength !== undefined && rawValue.length > field.maxLength) {
    return {
      kind: "error",
      issue: { code: "string_too_long", maxLength: field.maxLength },
    };
  }
  if (
    field.format !== undefined &&
    !isValidStringFormat(field.format, rawValue)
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
  const fieldErrors: Record<string, string> = {};
  const fieldIssues: Record<string, McpElicitationFieldIssue> = {};
  const validated: Record<string, McpElicitationContentValue> = {};

  for (const key of Object.keys(rawContent)) {
    if (
      RESERVED_PROPERTY_KEYS.has(key) ||
      !Object.hasOwn(schema.properties, key)
    ) {
      return {
        valid: false,
        fieldErrors,
        fieldIssues,
        formError: `Unexpected field "${key}"`,
      };
    }
  }

  for (const [key, field] of Object.entries(schema.properties)) {
    if (RESERVED_PROPERTY_KEYS.has(key)) {
      return {
        valid: false,
        fieldErrors,
        fieldIssues,
        formError: `Unexpected field "${key}"`,
      };
    }
    const outcome = validateSingleField(
      field,
      rawContent[key],
      requiredSet.has(key),
    );
    if (outcome.kind === "error") {
      fieldIssues[key] = outcome.issue;
      fieldErrors[key] = formatElicitationFieldIssue(outcome.issue);
    } else if (outcome.kind === "ok") {
      validated[key] = outcome.value;
    }
  }

  if (Object.keys(fieldErrors).length > 0) {
    return { valid: false, fieldErrors, fieldIssues };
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

export interface FormatElicitationIntentMessageArgs {
  readonly elicitationId: string;
  readonly title?: string;
  readonly source?: string;
  readonly action: "accept" | "decline";
  readonly content?: McpElicitationContent;
  readonly requestedSchema: McpElicitationRequestedSchema;
}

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

function markdownFenceFor(text: string): string {
  let maxBackticks = 2;
  let current = 0;
  for (let index = 0; index < text.length; index += 1) {
    if (text.charCodeAt(index) === 0x60) {
      current += 1;
      if (current > maxBackticks) {
        maxBackticks = current;
      }
    } else {
      current = 0;
    }
  }
  return "`".repeat(maxBackticks + 1);
}

export function formatElicitationIntentMessage(
  args: FormatElicitationIntentMessageArgs,
): string {
  const rawSubject = args.title ?? args.source ?? "form request";
  const subject = rawSubject.replace(/\s+/gu, " ").trim() || "form request";
  if (args.action === "decline") {
    const payload = JSON.stringify({
      elicitationId: args.elicitationId,
      action: "decline",
    });
    const fence = markdownFenceFor(payload);
    return `Declined "${subject}".\n\n${fence}json\n${payload}\n${fence}`;
  }

  const content = args.content ?? {};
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
  const fence = markdownFenceFor(payload);
  return `Submitted response for "${subject}"${summary}.\n\n${fence}json\n${payload}\n${fence}`;
}
