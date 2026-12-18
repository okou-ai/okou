import {
  array,
  discriminatedUnion,
  literal,
  object,
  string,
  uuid,
  type RefinementCtx,
  type infer as zInfer,
} from "zod";

import { decodeBase64UrlUtf8, encodeBase64UrlUtf8 } from "./mcp-elicitation";

export const CHAT_OPTIONS_PATH_PREFIX = "/options" as const;
export const CHAT_OPTIONS_MAX_URL_BYTES = 8192;
export const CHAT_OPTIONS_MIN_OPTIONS = 1;
export const CHAT_OPTIONS_MAX_OPTIONS = 6;
export const CHAT_OPTIONS_MIN_ACTIONS = 1;
export const CHAT_OPTIONS_MAX_ACTIONS = 2;
export const CHAT_OPTIONS_MAX_TITLE_LENGTH = 128;
export const CHAT_OPTIONS_MAX_NOTE_LENGTH = 512;
export const CHAT_OPTIONS_MAX_OPTION_ID_LENGTH = 64;
export const CHAT_OPTIONS_MAX_OPTION_LABEL_LENGTH = 128;
export const CHAT_OPTIONS_MAX_OPTION_DESCRIPTION_LENGTH = 512;
export const CHAT_OPTIONS_MAX_PREVIEW_LENGTH = 4000;
export const CHAT_OPTIONS_MAX_ACTION_LABEL_LENGTH = 128;
export const CHAT_OPTIONS_MAX_PREFILL_TEXT_LENGTH = 512;

const idSchema = uuid();

const boundedNonblank = (maxLength: number) => {
  return string().trim().min(1).max(maxLength);
};

const optionalBoundedText = (maxLength: number) => {
  return string()
    .max(maxLength)
    .transform((value) => {
      const trimmed = value.trim();
      return trimmed.length > 0 ? trimmed : undefined;
    })
    .optional();
};

function hasUniqueStrings(values: readonly string[]): boolean {
  return new Set(values).size === values.length;
}

export const chatOptionsOptionSchema = object({
  id: boundedNonblank(CHAT_OPTIONS_MAX_OPTION_ID_LENGTH),
  label: boundedNonblank(CHAT_OPTIONS_MAX_OPTION_LABEL_LENGTH),
  description: optionalBoundedText(CHAT_OPTIONS_MAX_OPTION_DESCRIPTION_LENGTH),
  preview: string()
    .max(CHAT_OPTIONS_MAX_PREVIEW_LENGTH)
    .refine(
      (value) => {
        return value.trim().length > 0;
      },
      { message: "Option preview must not be empty" },
    ),
}).strict();

const chatOptionsPrefillActionSchema = object({
  type: literal("prefill"),
  label: boundedNonblank(CHAT_OPTIONS_MAX_ACTION_LABEL_LENGTH),
  text: string()
    .max(CHAT_OPTIONS_MAX_PREFILL_TEXT_LENGTH)
    .refine(
      (value) => {
        return value.trim().length > 0;
      },
      { message: "Prefill text must not be empty" },
    ),
}).strict();

const chatOptionsConfirmActionSchema = object({
  type: literal("confirm"),
  label: boundedNonblank(CHAT_OPTIONS_MAX_ACTION_LABEL_LENGTH),
}).strict();

export const chatOptionsActionSchema = discriminatedUnion("type", [
  chatOptionsPrefillActionSchema,
  chatOptionsConfirmActionSchema,
]);

const chatOptionsSpecShape = {
  title: boundedNonblank(CHAT_OPTIONS_MAX_TITLE_LENGTH),
  note: optionalBoundedText(CHAT_OPTIONS_MAX_NOTE_LENGTH),
  options: array(chatOptionsOptionSchema)
    .min(CHAT_OPTIONS_MIN_OPTIONS)
    .max(CHAT_OPTIONS_MAX_OPTIONS),
  actions: array(chatOptionsActionSchema)
    .min(CHAT_OPTIONS_MIN_ACTIONS)
    .max(CHAT_OPTIONS_MAX_ACTIONS),
};

function validateChatOptionsCollections(
  spec: {
    readonly options: readonly { readonly id: string }[];
    readonly actions: readonly { readonly type: "prefill" | "confirm" }[];
  },
  ctx: RefinementCtx,
): void {
  if (
    !hasUniqueStrings(
      spec.options.map((option) => {
        return option.id;
      }),
    )
  ) {
    ctx.addIssue({
      code: "custom",
      message: "Option ids must be unique",
      path: ["options"],
    });
  }

  const actionTypes = spec.actions.map((action) => {
    return action.type;
  });
  if (!hasUniqueStrings(actionTypes)) {
    ctx.addIssue({
      code: "custom",
      message: "Action types must be unique",
      path: ["actions"],
    });
  }
  if (!actionTypes.includes("confirm")) {
    ctx.addIssue({
      code: "custom",
      message: 'Actions must include a "confirm" action',
      path: ["actions"],
    });
  }
}

export const chatOptionsSpecSchema = object(chatOptionsSpecShape)
  .strict()
  .superRefine(validateChatOptionsCollections);

export const chatOptionsPayloadSchema = object({
  v: literal(1),
  ...chatOptionsSpecShape,
})
  .strict()
  .superRefine(validateChatOptionsCollections);

export type ChatOptionsOption = zInfer<typeof chatOptionsOptionSchema>;
export type ChatOptionsAction = zInfer<typeof chatOptionsActionSchema>;
export type ChatOptionsSpec = zInfer<typeof chatOptionsSpecSchema>;
export type ChatOptionsPayload = zInfer<typeof chatOptionsPayloadSchema>;

function compactChatOptionsPayload(
  payload: ChatOptionsPayload,
): ChatOptionsPayload {
  const options = payload.options.map((option) => {
    return option.description === undefined
      ? { id: option.id, label: option.label, preview: option.preview }
      : option;
  });
  return payload.note === undefined
    ? {
        v: payload.v,
        title: payload.title,
        options,
        actions: payload.actions,
      }
    : {
        v: payload.v,
        title: payload.title,
        note: payload.note,
        options,
        actions: payload.actions,
      };
}

export interface BuildChatOptionsActionUrlArgs {
  readonly origin: string;
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ChatOptionsPayload;
}

export class ChatOptionsUrlTooLongError extends Error {}

export function buildChatOptionsActionUrl(
  args: BuildChatOptionsActionUrlArgs,
): string {
  const parsedRequestId = idSchema.parse(args.requestId);
  const parsedThreadId = idSchema.parse(args.threadId);
  const parsedPayload = compactChatOptionsPayload(
    chatOptionsPayloadSchema.parse(args.payload),
  );

  const encodedPayload = encodeBase64UrlUtf8(JSON.stringify(parsedPayload));
  const url = new URL(
    `${CHAT_OPTIONS_PATH_PREFIX}/${parsedRequestId.toLowerCase()}`,
    args.origin,
  );
  url.searchParams.append("payload", encodedPayload);
  // Always terminate the query string with the lowercase UUID so Markdown
  // autolinking never trims trailing base64url underscore characters.
  url.searchParams.append("threadId", parsedThreadId.toLowerCase());

  const serialized = url.toString();
  const byteLength = new TextEncoder().encode(serialized).byteLength;
  if (byteLength > CHAT_OPTIONS_MAX_URL_BYTES) {
    throw new ChatOptionsUrlTooLongError(
      `Options URL exceeds the ${CHAT_OPTIONS_MAX_URL_BYTES}-byte limit (${byteLength} bytes).`,
    );
  }
  return serialized;
}

export interface ParsedChatOptionsActionUrl {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ChatOptionsPayload;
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

export function parseChatOptionsActionUrlParts(
  url: URL,
  rawValue: string,
): ParsedChatOptionsActionUrl | null {
  const encoder = new TextEncoder();
  if (
    encoder.encode(rawValue).byteLength > CHAT_OPTIONS_MAX_URL_BYTES ||
    encoder.encode(url.href).byteLength > CHAT_OPTIONS_MAX_URL_BYTES ||
    rawValue.trim() !== rawValue ||
    hasControlChars(rawValue) ||
    url.hash !== "" ||
    url.username !== "" ||
    url.password !== "" ||
    url.searchParams.size !== 2 ||
    !url.pathname.startsWith(`${CHAT_OPTIONS_PATH_PREFIX}/`)
  ) {
    return null;
  }

  const parsedRequestId = idSchema.safeParse(
    url.pathname.slice(CHAT_OPTIONS_PATH_PREFIX.length + 1),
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

  const parsedPayload = chatOptionsPayloadSchema.safeParse(rawPayload);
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

export interface ChatOptionsSelection {
  readonly requestId: string;
  readonly optionId: string;
  readonly optionLabel: string;
}

const chatOptionsSelectionSchema = object({
  requestId: idSchema,
  optionId: boundedNonblank(CHAT_OPTIONS_MAX_OPTION_ID_LENGTH),
  optionLabel: boundedNonblank(CHAT_OPTIONS_MAX_OPTION_LABEL_LENGTH),
}).strict();

export interface FormatChatOptionsSelectionMessageArgs extends ChatOptionsSelection {
  readonly title: string;
}

function normalizeInlineLabel(value: string): string {
  return value.replace(/\s+/gu, " ").trim();
}

export function formatChatOptionsSelectionMessage(
  args: FormatChatOptionsSelectionMessageArgs,
): string {
  const title = normalizeInlineLabel(args.title);
  const optionLabel = normalizeInlineLabel(args.optionLabel);
  const payload = JSON.stringify({
    requestId: args.requestId,
    optionId: args.optionId,
    optionLabel: args.optionLabel,
  });
  return `Selected "${optionLabel}" for "${title}".\n\n\`\`\`json\n${payload}\n\`\`\``;
}

const CHAT_OPTIONS_JSON_FENCE_RE = /```json\n([^\n]+)\n```/u;

export function parseChatOptionsSelectionMessage(
  text: string,
  expectedRequestId: string,
): ChatOptionsSelection | null {
  const match = CHAT_OPTIONS_JSON_FENCE_RE.exec(text);
  if (!match?.[1]) {
    return null;
  }
  let raw: unknown;
  try {
    raw = JSON.parse(match[1]);
  } catch {
    return null;
  }
  const parsed = chatOptionsSelectionSchema.safeParse(raw);
  if (
    !parsed.success ||
    parsed.data.requestId.toLowerCase() !== expectedRequestId.toLowerCase()
  ) {
    return null;
  }
  return {
    requestId: parsed.data.requestId.toLowerCase(),
    optionId: parsed.data.optionId,
    optionLabel: parsed.data.optionLabel,
  };
}

export function resolveChatOptionsPrefillText(
  template: string,
  optionLabel: string,
): string {
  return template.replaceAll("{{option}}", optionLabel);
}
