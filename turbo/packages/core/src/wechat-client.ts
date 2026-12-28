import {
  wechatUpdatesSchema,
  wechatMessageSchema,
} from "@okouai/api-contracts/contracts/wechat-protocol";
import {
  array,
  number,
  object,
  string,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";
import { parseWechatJson } from "./wechat-json";
export const WECHAT_ORIGIN = "https://ilinkai.weixin.qq.com";
const REQUEST_TIMEOUT_MS = 40_000;
const TYPING_TIMEOUT_MS = 10_000;
/** Validate the initial Tencent iLink HTTPS service origin. */
export function wechatOrigin(value: string): string {
  const url = new URL(value);
  if (
    url.protocol !== "https:" ||
    url.username ||
    url.password ||
    url.port ||
    url.search ||
    url.hash ||
    url.pathname !== "/" ||
    !/^ilink[a-z0-9-]*\.weixin\.qq\.com$/u.test(url.hostname)
  ) {
    throw new Error("Invalid WeChat service origin");
  }
  return url.origin;
}
const baseInfo = Object.freeze({
  channel_version: "2.4.10",
  bot_agent: "Okou",
});
const resultSchema = object({
  ret: number().optional(),
  errcode: number().optional(),
  errmsg: string()
    .transform((message) => {
      return message.slice(0, 1024);
    })
    .optional(),
});
export class WechatSessionExpiredError extends Error {}
export class WechatRequestError extends Error {
  constructor(
    readonly statusCode: number,
    readonly ret?: number,
    readonly errcode?: number,
    readonly errmsg?: string,
  ) {
    super(
      ret === undefined && errcode === undefined
        ? `WeChat request failed (${statusCode})`
        : `WeChat rejected the request (ret=${ret ?? 0}, errcode=${errcode ?? 0})`,
    );
    this.name = "WechatRequestError";
  }
}
export function wechatRequest(
  baseUrl: string,
  path: string,
  body: unknown | undefined,
  token: string | undefined,
  signal: AbortSignal,
): Promise<unknown> {
  return requestWechat(
    baseUrl,
    path,
    body,
    token,
    AbortSignal.any([signal, AbortSignal.timeout(REQUEST_TIMEOUT_MS)]),
  );
}
async function requestWechatLongPoll(
  baseUrl: string,
  path: string,
  body: unknown | undefined,
  token: string | undefined,
  timeoutSignal: AbortSignal,
  signal: AbortSignal,
): Promise<unknown | null> {
  try {
    const result = await requestWechat(
      baseUrl,
      path,
      body,
      token,
      AbortSignal.any([signal, timeoutSignal]),
    );
    signal.throwIfAborted();
    return result;
  } catch (error) {
    signal.throwIfAborted();
    if (
      timeoutSignal.aborted &&
      (error === timeoutSignal.reason ||
        ((error instanceof Error || error instanceof DOMException) &&
          (error.name === "AbortError" || error.name === "TimeoutError")))
    ) {
      // Only this request's idle long-poll deadline is expected; caller
      // cancellation remains an error. workerd clones timeout DOMExceptions
      // instead of preserving identity.
      return null;
    }
    throw error;
  }
}
async function requestWechat(
  baseUrl: string,
  path: string,
  body: unknown | undefined,
  token: string | undefined,
  signal: AbortSignal,
): Promise<unknown> {
  const headers: Record<string, string> = {
    "iLink-App-Id": "bot",
    "iLink-App-ClientVersion": String((2 << 16) | (4 << 8) | 10),
  };
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    headers.AuthorizationType = "ilink_bot_token";
    headers["X-WECHAT-UIN"] = btoa(
      String(
        new DataView(
          crypto.getRandomValues(new Uint8Array(4)).buffer,
        ).getUint32(0),
      ),
    );
  }
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  const response = await fetch(`${wechatOrigin(baseUrl)}${path}`, {
    method: body === undefined ? "GET" : "POST",
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal,
  });
  if (!response.ok) {
    throw new WechatRequestError(response.status);
  }
  const text = await response.text();
  if (text.length > 2_000_000) {
    throw new Error("WeChat response exceeded the size limit");
  }
  const data = parseWechatJson(text);
  const result = resultSchema.parse(data);
  if (result.ret === -14 || result.errcode === -14) {
    throw new WechatSessionExpiredError("WeChat session expired");
  }
  if ((result.ret ?? 0) !== 0 || (result.errcode ?? 0) !== 0) {
    throw new WechatRequestError(
      response.status,
      result.ret,
      result.errcode,
      result.errmsg,
    );
  }
  return data;
}
const qrSchema = object({
  qrcode: string().min(1),
  qrcode_img_content: string().min(1),
});
export async function createWechatQr(signal: AbortSignal) {
  return qrSchema.parse(
    await wechatRequest(
      WECHAT_ORIGIN,
      "/ilink/bot/get_bot_qrcode?bot_type=3",
      { local_token_list: [] },
      undefined,
      signal,
    ),
  );
}
const qrStatusSchema = object({
  status: zEnum([
    "wait",
    "scaned",
    "need_verifycode",
    "verify_code_blocked",
    "expired",
    "scaned_but_redirect",
    "binded_redirect",
    "confirmed",
  ]),
  bot_token: string().optional(),
  ilink_bot_id: string().optional(),
  ilink_user_id: string().optional(),
  baseurl: string().optional(),
  redirect_host: string().optional(),
});
type WechatQrStatus = zInfer<typeof qrStatusSchema>;
export async function pollWechatQr(
  baseUrl: string,
  qr: string,
  verifyCode: string | undefined,
  signal: AbortSignal,
  startDeadline: typeof AbortSignal.timeout = AbortSignal.timeout,
): Promise<WechatQrStatus> {
  const query = new URLSearchParams({ qrcode: qr });
  const deadline = startDeadline(REQUEST_TIMEOUT_MS);
  if (verifyCode) {
    query.set("verify_code", verifyCode);
    // Submitting a verification code is not an idle scan wait; keep timeouts visible.
    return qrStatusSchema.parse(
      await requestWechat(
        baseUrl,
        `/ilink/bot/get_qrcode_status?${query}`,
        undefined,
        undefined,
        AbortSignal.any([signal, deadline]),
      ),
    );
  }
  const result = await requestWechatLongPoll(
    baseUrl,
    `/ilink/bot/get_qrcode_status?${query}`,
    undefined,
    undefined,
    deadline,
    signal,
  );
  return result === null ? { status: "wait" } : qrStatusSchema.parse(result);
}
const providerUpdatesSchema = wechatUpdatesSchema.extend({
  // One malformed provider input must not discard the rest of its batch.
  msgs: array(zUnknown())
    .transform((values) => {
      return values.flatMap((value) => {
        const parsed = wechatMessageSchema.safeParse(value);
        return parsed.success ? [parsed.data] : [];
      });
    })
    .optional(),
});
export async function getWechatUpdates(
  baseUrl: string,
  token: string,
  cursor: string,
  signal: AbortSignal,
  startDeadline: typeof AbortSignal.timeout = AbortSignal.timeout,
) {
  const result = await requestWechatLongPoll(
    baseUrl,
    "/ilink/bot/getupdates",
    { get_updates_buf: cursor, base_info: baseInfo },
    token,
    startDeadline(REQUEST_TIMEOUT_MS),
    signal,
  );
  return result === null ? null : providerUpdatesSchema.parse(result);
}
const wechatConfigSchema = object({
  typing_ticket: string().optional(),
});

export async function getWechatTypingTicket(
  args: {
    readonly baseUrl: string;
    readonly token: string;
    readonly senderId: string;
    readonly contextToken: string;
  },
  signal: AbortSignal,
): Promise<string | undefined> {
  const config = wechatConfigSchema.parse(
    await requestWechat(
      args.baseUrl,
      "/ilink/bot/getconfig",
      {
        ilink_user_id: args.senderId,
        context_token: args.contextToken,
        base_info: baseInfo,
      },
      args.token,
      AbortSignal.any([signal, AbortSignal.timeout(TYPING_TIMEOUT_MS)]),
    ),
  );
  return config.typing_ticket;
}

export async function sendWechatTyping(
  args: {
    readonly baseUrl: string;
    readonly token: string;
    readonly senderId: string;
    readonly typingTicket: string;
    readonly status: 1 | 2;
  },
  signal: AbortSignal,
): Promise<void> {
  await requestWechat(
    args.baseUrl,
    "/ilink/bot/sendtyping",
    {
      ilink_user_id: args.senderId,
      typing_ticket: args.typingTicket,
      status: args.status,
      base_info: baseInfo,
    },
    args.token,
    AbortSignal.any([signal, AbortSignal.timeout(TYPING_TIMEOUT_MS)]),
  );
}

export const wechatSendReceiptSchema = object({
  message_id: string().optional(),
});
export async function sendWechatText(
  args: {
    baseUrl: string;
    token: string;
    senderId: string;
    contextToken?: string;
    clientId: string;
    text: string;
  },
  signal: AbortSignal,
) {
  return wechatSendReceiptSchema.parse(
    await wechatRequest(
      args.baseUrl,
      "/ilink/bot/sendmessage",
      {
        base_info: baseInfo,
        msg: {
          from_user_id: "",
          to_user_id: args.senderId,
          client_id: args.clientId,
          message_type: 2,
          message_state: 2,
          context_token: args.contextToken,
          item_list: [{ type: 1, text_item: { text: args.text } }],
        },
      },
      args.token,
      signal,
    ),
  );
}
