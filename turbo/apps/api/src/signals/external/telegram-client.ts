import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { isAbortError, settle, settleIncludingAbort } from "../utils";
import { optionalEnv } from "../../lib/env";
import { boolean, literal, number, object, enum as zEnum } from "zod";

const DEFAULT_TELEGRAM_API_BASE = "https://api.telegram.org/bot";

interface TelegramApiErrorPayload {
  readonly ok: false;
  readonly description: string;
  readonly error_code?: number;
}

function isTelegramApiErrorPayload(
  value: unknown,
): value is TelegramApiErrorPayload {
  return (
    typeof value === "object" &&
    value !== null &&
    "ok" in value &&
    (value as TelegramApiErrorPayload).ok === false
  );
}

interface TelegramApiErrorShape {
  readonly status: number;
  readonly description: string | undefined;
}

class TelegramApiError extends Error implements TelegramApiErrorShape {
  readonly status: number;
  readonly description: string | undefined;

  constructor(status: number, statusText: string, description?: string) {
    super(
      description
        ? `Telegram API error: ${status} ${description}`
        : `Telegram API error: ${status} ${statusText}`,
    );
    this.name = "TelegramApiError";
    this.status = status;
    this.description = description;
  }
}

export function isTelegramApiError(
  value: unknown,
): value is Error & TelegramApiErrorShape {
  return value instanceof TelegramApiError;
}

function resolveTelegramApiBase(): string {
  const telegramApiUrl = optionalEnv("TELEGRAM_API_URL");
  if (telegramApiUrl) {
    return telegramApiUrl;
  }

  return DEFAULT_TELEGRAM_API_BASE;
}

function buildTelegramApiUrl(token: string, method: string): string {
  return `${resolveTelegramApiBase()}${token}/${method}`;
}

function buildTelegramApiHeaders(): Record<string, string> {
  return { "Content-Type": "application/json" };
}

async function callTelegramApi<T>(
  token: string,
  method: string,
  params?: Record<string, string>,
  signal?: AbortSignal,
): Promise<T> {
  const url = buildTelegramApiUrl(token, method);
  const responseResult = await settle(
    accept(
      fetch(
        `${url}${params ? `?${new URLSearchParams(params).toString()}` : ""}`,
        { signal },
      ),
      [200],
    ),
  );
  let response: Response;
  if (responseResult.ok) {
    response = responseResult.value;
  } else {
    if (!(responseResult.error instanceof HttpStatusError)) {
      throw responseResult.error;
    }
    response = responseResult.error.response;
  }

  const data: unknown = await response.json();

  const errorPayload = isTelegramApiErrorPayload(data) ? data : null;

  if (!responseResult.ok || errorPayload) {
    throw new TelegramApiError(
      errorPayload?.error_code ?? response.status,
      response.statusText,
      errorPayload?.description,
    );
  }

  return data as T;
}

interface TelegramFile {
  readonly file_id: string;
  readonly file_path?: string;
  readonly file_size?: number;
}

export async function getFile(
  token: string,
  fileId: string,
  signal?: AbortSignal,
): Promise<TelegramFile> {
  const result = await callTelegramApi<{
    readonly ok: true;
    readonly result: TelegramFile;
  }>(token, "getFile", { file_id: fileId }, signal);
  return result.result;
}

const telegramChatAccessSchema = object({
  id: number().int(),
  type: zEnum(["private", "group", "supergroup", "channel"]),
  permissions: object({
    can_send_messages: boolean().optional(),
    can_send_documents: boolean().optional(),
  }).optional(),
});
const telegramMemberAccessSchema = object({
  user: object({ id: number().int() }),
  status: zEnum([
    "creator",
    "administrator",
    "member",
    "restricted",
    "left",
    "kicked",
  ]),
  is_member: boolean().optional(),
  can_post_messages: boolean().optional(),
  can_send_messages: boolean().optional(),
  can_send_documents: boolean().optional(),
});

/** Resolve aliases before authorizing both principals against the actual chat. */
export async function checkTelegramConversationAccess(
  args: {
    token: string;
    chatId: string;
    userId: string;
    botId: string;
    mode: "read" | "message" | "document";
  },
  signal: AbortSignal,
): Promise<string | null> {
  const response = await callTelegramApi<{ result: unknown }>(
    args.token,
    "getChat",
    { chat_id: args.chatId },
    signal,
  );
  const chat = telegramChatAccessSchema.parse(response.result);
  const chatId = String(chat.id);
  if (!args.chatId.startsWith("@") && args.chatId !== chatId) {
    return null;
  }
  if (chat.type === "private") {
    // Outbound DMs follow Telegram's bot reachability rules. They confer no
    // authority to read the recipient's private conversation or attachments.
    return args.mode === "read" && chatId !== args.userId ? null : chatId;
  }
  const members = await Promise.all(
    [args.userId, args.botId].map(async (userId) => {
      const result = await callTelegramApi<{ result: unknown }>(
        args.token,
        "getChatMember",
        { chat_id: chatId, user_id: userId },
        signal,
      );
      const member = telegramMemberAccessSchema.parse(result.result);
      if (
        String(member.user.id) !== userId ||
        member.status === "left" ||
        member.status === "kicked" ||
        (member.status === "restricted" && member.is_member !== true)
      ) {
        return false;
      }
      if (args.mode === "read") {
        return true;
      }
      if (chat.type === "channel") {
        return (
          member.status === "creator" ||
          (member.status === "administrator" &&
            member.can_post_messages === true)
        );
      }
      if (member.status === "creator" || member.status === "administrator") {
        return true;
      }
      const permissions =
        member.status === "restricted" ? member : chat.permissions;
      return args.mode === "document"
        ? permissions?.can_send_documents === true
        : permissions?.can_send_messages === true;
    }),
  );
  return members.every(Boolean) ? chatId : null;
}

export function buildFileDownloadUrl(token: string, filePath: string): string {
  return `https://api.telegram.org/file/bot${token}/${filePath}`;
}

export interface TelegramUserProfilePhoto {
  readonly file_id: string;
  readonly file_unique_id?: string;
  readonly width: number;
  readonly height: number;
  readonly file_size?: number;
}

export async function getUserProfilePhotos(
  token: string,
  userId: string | number,
  limit: number,
): Promise<readonly (readonly TelegramUserProfilePhoto[])[]> {
  const result = await callTelegramApi<{
    readonly ok: true;
    readonly result: {
      readonly total_count: number;
      readonly photos: readonly (readonly TelegramUserProfilePhoto[])[];
    };
  }>(token, "getUserProfilePhotos", {
    user_id: String(userId),
    limit: String(limit),
  });
  return result.result.photos;
}

/**
 * Send a chat action (e.g. typing indicator) to a Telegram chat.
 *
 * Uses POST with a JSON body to match how the Telegram Bot API is invoked
 * for state-changing methods. Response failures throw — callers that want
 * best-effort behaviour wrap the call themselves.
 */
export async function sendChatAction(
  token: string,
  chatId: string,
  action: string,
): Promise<void> {
  const response = await accept(
    fetch(buildTelegramApiUrl(token, "sendChatAction"), {
      method: "POST",
      headers: buildTelegramApiHeaders(),
      body: JSON.stringify({ chat_id: chatId, action }),
    }),
    [200],
  );

  const data: unknown = await response.json();
  if (isTelegramApiErrorPayload(data)) {
    throw new Error(`Telegram API error: ${data.description}`);
  }
}

/**
 * Delete a Telegram message.
 *
 * Response failures throw; callers that want best-effort cleanup should use
 * settle around this function.
 */
export async function deleteMessage(
  token: string,
  chatId: string,
  messageId: number,
): Promise<void> {
  const response = await accept(
    fetch(buildTelegramApiUrl(token, "deleteMessage"), {
      method: "POST",
      headers: buildTelegramApiHeaders(),
      body: JSON.stringify({ chat_id: chatId, message_id: messageId }),
    }),
    [200],
  );

  const data: unknown = await response.json();
  if (isTelegramApiErrorPayload(data)) {
    throw new Error(`Telegram API error: ${data.description}`);
  }
}

type TelegramResponseFailureReason = "provider_rejected" | "http_error";

const transportCode = zEnum([
  "EAI_AGAIN",
  "ENOTFOUND",
  "ECONNREFUSED",
  "ECONNRESET",
  "ENETUNREACH",
  "EPIPE",
  "ETIMEDOUT",
  "UND_ERR_SOCKET",
  "UND_ERR_ABORTED",
  "UND_ERR_RES_CONTENT_LENGTH_MISMATCH",
  "ABORT_ERR",
  "UND_ERR_CONNECT_TIMEOUT",
  "UND_ERR_HEADERS_TIMEOUT",
  "UND_ERR_BODY_TIMEOUT",
  "CERT_HAS_EXPIRED",
  "ERR_TLS_CERT_ALTNAME_INVALID",
  "UNABLE_TO_VERIFY_LEAF_SIGNATURE",
]);

export class TelegramSendFailure extends Error {
  readonly transportCode: string | undefined;

  constructor(
    readonly reason:
      | TelegramResponseFailureReason
      | "no_response"
      | "unreadable_response"
      | "invalid_receipt",
    readonly httpStatus?: number,
    error?: unknown,
  ) {
    super(`Telegram sendMessage failed: ${reason}`);
    this.name = isAbortError(error) ? "AbortError" : "TelegramSendFailure";
    const cause = error instanceof Error ? error.cause : undefined;
    for (const source of [cause, error]) {
      if (typeof source === "object" && source !== null && "code" in source) {
        const code = transportCode.safeParse(source.code);
        if (code.success) {
          this.transportCode = code.data;
          break;
        }
      }
    }
  }
}

export type SendTelegramMessageResult =
  | {
      readonly kind: "ok";
      readonly messageId: number;
      readonly chatId: string;
    }
  | {
      readonly kind: "telegram-error";
      readonly reason: TelegramResponseFailureReason;
      readonly status: number;
      readonly description: string | undefined;
    };

export interface TelegramReplyMarkup {
  readonly inline_keyboard: readonly (readonly (
    | { readonly text: string; readonly url: string }
    | { readonly text: string; readonly callback_data: string }
  )[])[];
}

export async function answerTelegramCallbackQuery(
  token: string,
  callbackQueryId: string,
  text: string | undefined,
  signal: AbortSignal,
): Promise<void> {
  await callTelegramApi<boolean>(
    token,
    "answerCallbackQuery",
    {
      callback_query_id: callbackQueryId,
      ...(text ? { text: text.slice(0, 200), show_alert: "true" } : {}),
    },
    signal,
  );
}

const sentMessageReceipt = object({
  ok: literal(true),
  result: object({
    message_id: number().int().nonnegative(),
    chat: object({ id: number().int() }),
  }),
});

/**
 * Send a Telegram message using the bot API and surface upstream HTTP status
 * via a result-union. Callers map status >= 500 to 502 and status < 500 to 400
 * (Telegram client error). HTTP acceptance failures become the provider result
 * consumed by the route.
 */
export async function sendMessage(
  token: string,
  chatId: string,
  text: string,
  options: {
    readonly replyToMessageId?: number;
    readonly messageThreadId?: number;
    readonly replyMarkup?: TelegramReplyMarkup;
  } = {},
): Promise<SendTelegramMessageResult> {
  const payload: Record<string, unknown> = {
    chat_id: chatId,
    text,
    parse_mode: "HTML",
  };
  if (options.replyToMessageId !== undefined) {
    payload.reply_parameters = { message_id: options.replyToMessageId };
  }
  if (options.messageThreadId !== undefined) {
    payload.message_thread_id = options.messageThreadId;
  }
  if (options.replyMarkup !== undefined) {
    payload.reply_markup = options.replyMarkup;
  }

  const responseResult = await settleIncludingAbort(
    accept(
      fetch(buildTelegramApiUrl(token, "sendMessage"), {
        method: "POST",
        headers: buildTelegramApiHeaders(),
        body: JSON.stringify(payload),
      }),
      [200],
    ),
  );
  let response: Response;
  if (responseResult.ok) {
    response = responseResult.value;
  } else {
    if (!(responseResult.error instanceof HttpStatusError)) {
      throw new TelegramSendFailure(
        "no_response",
        undefined,
        responseResult.error,
      );
    }
    response = responseResult.error.response;
  }

  const body = await settleIncludingAbort(response.json());
  if (!body.ok) {
    throw new TelegramSendFailure(
      "unreadable_response",
      response.status,
      body.error,
    );
  }
  const data: unknown = body.value;
  const rejected = isTelegramApiErrorPayload(data);
  if (rejected || !responseResult.ok) {
    const description =
      typeof data === "object" &&
      data !== null &&
      "description" in data &&
      typeof data.description === "string"
        ? data.description
        : undefined;
    return {
      kind: "telegram-error",
      reason: rejected ? "provider_rejected" : "http_error",
      status: response.status,
      description,
    };
  }

  const receipt = sentMessageReceipt.safeParse(data);
  if (!receipt.success) {
    throw new TelegramSendFailure("invalid_receipt", response.status);
  }
  return {
    kind: "ok",
    messageId: receipt.data.result.message_id,
    chatId: String(receipt.data.result.chat.id),
  };
}

export interface TelegramDocument {
  readonly file_id: string;
  readonly file_unique_id: string;
  readonly file_name?: string;
  readonly mime_type?: string;
  readonly file_size?: number;
}

interface TelegramSentDocumentMessage {
  readonly message_id: number;
  readonly chat: { readonly id: number };
  readonly document?: TelegramDocument;
}

export type SendTelegramDocumentResult =
  | {
      readonly kind: "ok";
      readonly messageId: number;
      readonly chatId: string;
      readonly document: TelegramDocument | undefined;
    }
  | {
      readonly kind: "telegram-error";
      readonly status: number;
      readonly description: string | undefined;
    };

/**
 * Send a Telegram document using the bot API and surface upstream HTTP status
 * via a result-union. Callers map status >= 500 to 502 and status < 500 to 400
 * (Telegram client error). HTTP acceptance failures become the provider result
 * consumed by the route.
 */
export async function sendDocument(
  token: string,
  chatId: string,
  document: string,
  options: {
    readonly caption?: string;
    readonly parseMode?: "HTML";
    readonly messageThreadId?: number;
  } = {},
): Promise<SendTelegramDocumentResult> {
  const payload: Record<string, unknown> = {
    chat_id: chatId,
    document,
  };
  if (options.caption !== undefined) {
    payload.caption = options.caption;
  }
  if (options.parseMode !== undefined) {
    payload.parse_mode = options.parseMode;
  }
  if (options.messageThreadId !== undefined) {
    payload.message_thread_id = options.messageThreadId;
  }

  const responseResult = await settle(
    accept(
      fetch(buildTelegramApiUrl(token, "sendDocument"), {
        method: "POST",
        headers: buildTelegramApiHeaders(),
        body: JSON.stringify(payload),
      }),
      [200],
    ),
  );
  let response: Response;
  if (responseResult.ok) {
    response = responseResult.value;
  } else {
    if (!(responseResult.error instanceof HttpStatusError)) {
      throw responseResult.error;
    }
    response = responseResult.error.response;
  }

  const data: unknown = await response.json();

  if (!responseResult.ok) {
    const description =
      data && typeof data === "object" && "description" in data
        ? typeof (data as { description: unknown }).description === "string"
          ? ((data as { description: string }).description as string)
          : undefined
        : undefined;
    return {
      kind: "telegram-error",
      status: response.status,
      description,
    };
  }

  if (isTelegramApiErrorPayload(data)) {
    return {
      kind: "telegram-error",
      status: response.status,
      description: data.description,
    };
  }

  const success = data as {
    readonly ok: true;
    readonly result: TelegramSentDocumentMessage;
  };
  return {
    kind: "ok",
    messageId: success.result.message_id,
    chatId: String(success.result.chat.id),
    document: success.result.document,
  };
}
