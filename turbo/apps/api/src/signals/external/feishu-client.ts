import { feishuHistoryMessageSchema } from "@okouai/api-contracts/validators/feishu-history";
import { FEISHU_MINUTES_OAUTH_SCOPES } from "@okouai/api-contracts/validators/feishu-connect";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { readBoundedResponseText, safeJsonParse, settle } from "../utils";
import { isFeishuInstallationEnabled$ } from "../services/feishu-config";
import {
  FEISHU_PLATFORMS,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import {
  array,
  boolean,
  int32,
  number,
  object,
  string,
  type infer as zInfer,
  type ZodType,
} from "zod";

import { eq } from "drizzle-orm";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { db$, writeDb$ } from "./db";
import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { nowDate } from "../../lib/time";
import { logger } from "../../lib/log";
import {
  decryptPersistentSecretValue,
  encryptPersistentSecretValue,
} from "../services/crypto.utils";

const TOKEN_REFRESH_WINDOW_MS = 3 * 60 * 1000;
const L = logger("FeishuClient");

const tenantAccessTokenResponseSchema = object({
  code: number(),
  msg: string().optional(),
  tenant_access_token: string().optional(),
  expire: number().optional(),
});

const feishuBotInfoSchema = object({
  open_id: string().optional(),
  app_name: string().optional(),
  avatar_url: string().optional(),
});

const feishuBotInfoResponseSchema = object({
  code: number(),
  msg: string().optional(),
  bot: feishuBotInfoSchema.optional(),
  data: object({ bot: feishuBotInfoSchema.optional() }).optional(),
});

const feishuOAuthTokenResponseSchema = object({
  code: number(),
  msg: string().optional(),
  error: string().optional(),
  error_description: string().optional(),
  access_token: string().optional(),
  refresh_token: string().optional(),
  expires_in: number().optional(),
});

const feishuUserInfoResponseSchema = object({
  code: number(),
  msg: string().optional(),
  data: object({
    name: string().optional(),
    open_id: string().optional(),
    tenant_key: string().optional(),
  }).optional(),
});

const feishuResponseSchema = object({
  code: number(),
  msg: string().optional(),
});

const feishuMessageResponseSchema = feishuResponseSchema.extend({
  data: object({
    message_id: string().optional(),
    chat_id: string().optional(),
  }).optional(),
});

const feishuFileResponseSchema = feishuResponseSchema.extend({
  data: object({ file_key: string().optional() }).optional(),
});

const feishuReactionResponseSchema = feishuResponseSchema.extend({
  data: object({ reaction_id: string().optional() }).optional(),
});

const feishuMessageHistoryResponseSchema = feishuResponseSchema.extend({
  data: object({
    items: array(feishuHistoryMessageSchema).optional(),
    has_more: boolean().optional(),
    page_token: string().optional(),
  }).optional(),
});

interface FeishuTenantAccessToken {
  readonly token: string;
  readonly expiresInSeconds: number;
}

interface FeishuBotInfo {
  readonly openId: string;
  readonly name: string;
  readonly avatarUrl: string | null;
}

export interface FeishuOutboundMessage {
  readonly msgType: "file" | "interactive" | "text";
  readonly content: Readonly<Record<string, unknown>>;
}

export interface FeishuSentMessage {
  readonly messageId: string;
  readonly chatId: string | null;
}

export type FeishuHistoryMessage = zInfer<typeof feishuHistoryMessageSchema>;

export interface FeishuUserInfo {
  readonly name: string | null;
  readonly openId: string;
  readonly tenantKey: string | null;
}

interface FeishuOAuthToken {
  readonly accessToken: string;
  readonly refreshToken: string | null;
  readonly expiresInSeconds: number;
}

export class FeishuApiError extends Error {
  constructor(
    message: string,
    readonly routeStatus: 400 | 403 | 502,
    readonly upstreamStatusCode?: number,
  ) {
    super(message);
  }
}

export class InvalidFeishuCredentialsError extends FeishuApiError {
  constructor(message: string) {
    super(message, 400);
  }
}

export class FeishuOAuthTokenError extends FeishuApiError {
  constructor(
    message: string,
    routeStatus: 400 | 502,
    readonly code: number,
    readonly oauthError: string | undefined,
  ) {
    super(message, routeStatus);
  }
}

async function readFeishuOAuthToken(
  pending: Promise<Response>,
  providerName: string,
  operation: "exchange" | "token refresh",
): Promise<FeishuOAuthToken> {
  const result = await settle(accept(pending, [200]));
  let response: Response;
  if (result.ok) {
    response = result.value;
  } else if (result.error instanceof HttpStatusError) {
    response = result.error.response;
  } else {
    throw result.error;
  }
  const parsed = feishuOAuthTokenResponseSchema.parse(await response.json());
  if (parsed.code !== 0) {
    throw new FeishuOAuthTokenError(
      parsed.error_description ??
        parsed.msg ??
        `${providerName} OAuth ${operation} failed`,
      response.status >= 500 ? 502 : 400,
      parsed.code,
      parsed.error,
    );
  }
  if (!result.ok || !parsed.access_token || parsed.expires_in === undefined) {
    throw new FeishuApiError(
      `${providerName} OAuth token response is incomplete`,
      502,
    );
  }
  return {
    accessToken: parsed.access_token,
    refreshToken: parsed.refresh_token ?? null,
    expiresInSeconds: parsed.expires_in,
  };
}

function tokenIsFresh(expiresAt: Date | null): boolean {
  return (
    expiresAt !== null &&
    expiresAt.getTime() > nowDate().getTime() + TOKEN_REFRESH_WINDOW_MS
  );
}

async function readJson(
  response: Response | Promise<Response>,
  providerName: string,
): Promise<unknown> {
  const result = await settle(accept(Promise.resolve(response), [200]));
  if (!result.ok) {
    if (result.error instanceof HttpStatusError) {
      throw new FeishuApiError(
        `${providerName} API returned HTTP ${result.error.status}`,
        result.error.status >= 500 ? 502 : 400,
      );
    }
    throw result.error;
  }
  return result.value.json();
}

export { readJson as readFeishuResponseJson };

function feishuPlatform(platform?: FeishuPlatform) {
  return FEISHU_PLATFORMS[platform ?? "feishu"];
}

function parseFeishuApiResponse<
  T extends { readonly code: number; readonly msg?: string },
>(
  schema: ZodType<T>,
  value: unknown,
  fallbackError: string,
  createError: (message: string) => FeishuApiError = (message) => {
    return new FeishuApiError(message, 400);
  },
): T {
  const parsed = schema.parse(value);
  if (parsed.code !== 0) {
    throw createError(parsed.msg ?? fallbackError);
  }
  return parsed;
}

function postFeishuOAuthToken(
  args: {
    readonly appId: string;
    readonly platform?: FeishuPlatform;
    readonly appSecret: string;
  },
  grantPayload: Readonly<Record<string, string>>,
  operation: "exchange" | "token refresh",
  signal: AbortSignal,
): Promise<FeishuOAuthToken> {
  const platform = feishuPlatform(args.platform);
  const response = fetch(
    `${platform.apiOrigin}/open-apis/authen/v2/oauth/token`,
    {
      method: "POST",
      headers: { "content-type": "application/json; charset=utf-8" },
      body: JSON.stringify({
        client_id: args.appId,
        client_secret: args.appSecret,
        ...grantPayload,
      }),
      signal,
    },
  );
  return readFeishuOAuthToken(response, platform.name, operation);
}

export async function fetchFeishuTenantAccessToken(
  args: {
    readonly appId: string;
    readonly platform?: FeishuPlatform;
    readonly appSecret: string;
  },
  signal: AbortSignal,
): Promise<FeishuTenantAccessToken> {
  const platform = feishuPlatform(args.platform);
  const response = fetch(
    `${platform.apiOrigin}/open-apis/auth/v3/tenant_access_token/internal`,
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        app_id: args.appId,
        app_secret: args.appSecret,
      }),
      signal,
    },
  );
  const parsed = parseFeishuApiResponse(
    tenantAccessTokenResponseSchema,
    await readJson(response, platform.name),
    `${platform.name} rejected the app credentials`,
    (message) => {
      return new InvalidFeishuCredentialsError(message);
    },
  );
  if (!parsed.tenant_access_token || !parsed.expire) {
    throw new FeishuApiError(
      `${platform.name} tenant access token response is incomplete`,
      502,
    );
  }
  return {
    token: parsed.tenant_access_token,
    expiresInSeconds: parsed.expire,
  };
}

export async function fetchFeishuBotInfo(
  args: {
    readonly tenantAccessToken: string;
    readonly platform?: FeishuPlatform;
  },
  signal: AbortSignal,
): Promise<FeishuBotInfo> {
  const platform = feishuPlatform(args.platform);
  const response = fetch(`${platform.apiOrigin}/open-apis/bot/v3/info`, {
    headers: {
      authorization: `Bearer ${args.tenantAccessToken}`,
      "content-type": "application/json; charset=utf-8",
    },
    signal,
  });
  const parsed = parseFeishuApiResponse(
    feishuBotInfoResponseSchema,
    await readJson(response, platform.name),
    `${platform.name} bot info request failed`,
  );
  const bot = parsed.bot ?? parsed.data?.bot;
  if (!bot?.open_id || !bot.app_name) {
    throw new FeishuApiError(
      `${platform.name} bot info response is incomplete`,
      502,
    );
  }
  return {
    openId: bot.open_id,
    name: bot.app_name,
    avatarUrl: bot.avatar_url ?? null,
  };
}

export function exchangeFeishuOAuthCode(
  args: {
    readonly appId: string;
    readonly platform?: FeishuPlatform;
    readonly appSecret: string;
    readonly code: string;
    readonly redirectUri: string;
  },
  signal: AbortSignal,
): Promise<FeishuOAuthToken> {
  return postFeishuOAuthToken(
    args,
    {
      grant_type: "authorization_code",
      code: args.code,
      redirect_uri: args.redirectUri,
    },
    "exchange",
    signal,
  );
}

export function refreshFeishuOAuthToken(
  args: {
    readonly appId: string;
    readonly platform?: FeishuPlatform;
    readonly appSecret: string;
    readonly refreshToken: string;
  },
  signal: AbortSignal,
): Promise<FeishuOAuthToken> {
  return postFeishuOAuthToken(
    args,
    {
      grant_type: "refresh_token",
      refresh_token: args.refreshToken,
    },
    "token refresh",
    signal,
  );
}

export async function fetchFeishuUserInfo(
  args: {
    readonly userAccessToken: string;
    readonly platform?: FeishuPlatform;
  },
  signal: AbortSignal,
): Promise<FeishuUserInfo> {
  const platform = feishuPlatform(args.platform);
  const response = fetch(
    `${platform.apiOrigin}/open-apis/authen/v1/user_info`,
    {
      headers: {
        authorization: `Bearer ${args.userAccessToken}`,
        "content-type": "application/json; charset=utf-8",
      },
      signal,
    },
  );
  const parsed = parseFeishuApiResponse(
    feishuUserInfoResponseSchema,
    await readJson(response, platform.name),
    `${platform.name} user info request failed`,
  );
  if (!parsed.data?.open_id) {
    throw new FeishuApiError(
      `${platform.name} user info response is incomplete`,
      502,
    );
  }
  return {
    name: parsed.data.name ?? null,
    openId: parsed.data.open_id,
    tenantKey: parsed.data.tenant_key ?? null,
  };
}

export interface FeishuRequestContext {
  readonly token: string;
  readonly apiOrigin: string;
  readonly providerName: string;
}

export const resolveFeishuInstallationCredentials$ = command(
  async (
    { set },
    installation: typeof feishuOrgInstallations.$inferSelect,
    signal: AbortSignal,
  ): Promise<FeishuRequestContext> => {
    if (installation.removedAt || installation.installationType !== "custom") {
      throw new FeishuApiError("This bot installation has been removed", 403);
    }
    const context = { orgId: installation.orgId };
    const platform = FEISHU_PLATFORMS[installation.platform];
    if (
      installation.encryptedTenantAccessToken &&
      tokenIsFresh(installation.tenantAccessTokenExpiresAt)
    ) {
      const cachedToken = await decryptPersistentSecretValue(
        installation.encryptedTenantAccessToken,
        context,
      );
      signal.throwIfAborted();
      return {
        token: cachedToken,
        apiOrigin: platform.apiOrigin,
        providerName: platform.name,
      };
    }
    const appSecret = await decryptPersistentSecretValue(
      installation.encryptedAppSecret,
      context,
    );
    signal.throwIfAborted();
    const token = await fetchFeishuTenantAccessToken(
      {
        appId: installation.appId,
        platform: installation.platform,
        appSecret,
      },
      signal,
    );
    const encryptedToken = await encryptPersistentSecretValue(
      token.token,
      context,
    );
    signal.throwIfAborted();
    await set(writeDb$)
      .update(feishuOrgInstallations)
      .set({
        encryptedTenantAccessToken: encryptedToken,
        tenantAccessTokenExpiresAt: new Date(
          nowDate().getTime() + token.expiresInSeconds * 1000,
        ),
        updatedAt: nowDate(),
      })
      .where(eq(feishuOrgInstallations.id, installation.id));
    signal.throwIfAborted();
    return {
      token: token.token,
      apiOrigin: platform.apiOrigin,
      providerName: platform.name,
    };
  },
);

export const loadFeishuInstallationContext$ = command(
  async (
    { get, set },
    args: {
      readonly installationId: string;
      readonly disabledMessage?: string;
      readonly useWriteDb?: boolean;
    },
    signal: AbortSignal,
  ): Promise<FeishuRequestContext & { readonly platform: FeishuPlatform }> => {
    const db = args.useWriteDb ? set(writeDb$) : get(db$);
    const [installation] = await db
      .select()
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.id, args.installationId))
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      throw new Error("Bot installation not found");
    }
    if (
      !(await set(isFeishuInstallationEnabled$, installation, signal, {
        useWriteDb: args.useWriteDb,
      }))
    ) {
      throw new FeishuApiError(
        args.disabledMessage ?? "Lark integration is not enabled",
        403,
      );
    }
    const context = await set(
      resolveFeishuInstallationCredentials$,
      installation,
      signal,
    );
    return { ...context, platform: installation.platform };
  },
);

const feishuAppScopesResponse = feishuResponseSchema.extend({
  data: object({
    app: object({
      app_id: string(),
      scopes: array(object({ scope: string(), token_types: array(string()) })),
    }),
  }),
});

// An unconfigured scope makes Feishu reject the entire OAuth request (20027).
// Use the app identity only to read its own configuration, never meeting content.
export const loadFeishuMinutesOAuthScopes$ = command(
  async (
    { set },
    args: { readonly installationId: string; readonly appId: string },
    signal: AbortSignal,
  ): Promise<readonly string[] | null> => {
    const installation = await settle(
      set(
        loadFeishuInstallationContext$,
        { installationId: args.installationId, useWriteDb: true },
        signal,
      ),
      signal,
    );
    if (!installation.ok) {
      if (installation.error instanceof FeishuApiError) {
        return null;
      }
      throw installation.error;
    }

    // Only scope discovery is optional. A missing grant never adds a scope.
    const { apiOrigin, token, providerName } = installation.value;
    const response = fetch(
      `${apiOrigin}/open-apis/application/v6/applications/me?lang=zh_cn`,
      {
        headers: { authorization: `Bearer ${token}` },
        signal: AbortSignal.any([signal, AbortSignal.timeout(3000)]),
      },
    );
    const lookup = await settle(readJson(response, providerName), signal);
    const result = lookup.ok
      ? feishuAppScopesResponse.safeParse(lookup.value).data
      : undefined;
    if (result?.code !== 0 || result.data.app.app_id !== args.appId) {
      L.warn(
        "Cannot verify Feishu Minutes permissions, requesting base scopes only",
        { installationId: args.installationId },
      );
      return [];
    }
    const { scopes } = result.data.app;
    return FEISHU_MINUTES_OAUTH_SCOPES.filter((name) => {
      return scopes.some((entry) => {
        return entry.scope === name && entry.token_types.includes("user");
      });
    });
  },
);

interface FeishuResource {
  readonly installationId: string;
  readonly messageId: string;
  readonly fileKey: string;
  readonly resourceType: "file" | "image";
}

export const feishuResourceCredentials$ = command(
  async ({ get, set }, installationId: string, signal: AbortSignal) => {
    const [installation] = await get(db$)
      .select()
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.id, installationId))
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      throw new Error("Bot installation not found");
    }
    if (installation.platform === "lark") {
      if (!installation.ownerUserId) {
        throw new FeishuApiError("Lark integration is not enabled", 403);
      }
      const context = await set(
        loadUserFeatureSwitchContext$,
        installation.orgId,
        installation.ownerUserId,
        signal,
      );
      signal.throwIfAborted();
      if (!isFeatureEnabled(FEISHU_PLATFORMS.lark.featureSwitch, context)) {
        throw new FeishuApiError("Lark integration is not enabled", 403);
      }
    }
    return await set(
      resolveFeishuInstallationCredentials$,
      installation,
      signal,
    );
  },
);

export async function fetchFeishuResource(
  { token, apiOrigin, providerName }: FeishuRequestContext,
  args: FeishuResource,
  signal: AbortSignal,
) {
  const url = new URL(
    `${apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(args.messageId)}/resources/${encodeURIComponent(args.fileKey)}`,
  );
  url.searchParams.set("type", args.resourceType);
  const result = await settle(
    accept(
      fetch(url, {
        headers: { authorization: `Bearer ${token}` },
        signal,
      }),
      [200],
    ),
    signal,
  );
  signal.throwIfAborted();
  if (!result.ok) {
    if (result.error instanceof HttpStatusError) {
      throw new FeishuApiError(
        `${providerName} file download returned HTTP ${result.error.status}`,
        result.error.status >= 500 ? 502 : 400,
        result.error.status,
      );
    }
    throw result.error;
  }
  return result.value;
}

export const downloadFeishuMessageResource$ = command(
  async ({ set }, args: FeishuResource, signal: AbortSignal) => {
    const access = await set(
      feishuResourceCredentials$,
      args.installationId,
      signal,
    );
    return await fetchFeishuResource(access, args, signal);
  },
);

export function feishuFileUploadForm(args: {
  readonly filename: string;
  readonly contentType: string;
  readonly content: Buffer;
}): FormData {
  const form = new FormData();
  form.set("file_type", "stream");
  form.set("file_name", args.filename);
  form.set(
    "file",
    new Blob([Uint8Array.from(args.content)], { type: args.contentType }),
    args.filename,
  );
  return form;
}

export function parseFeishuFileUploadResponse(
  value: unknown,
  providerName: string,
): string {
  const parsed = parseFeishuApiResponse(
    feishuFileResponseSchema,
    value,
    `${providerName} file upload failed`,
  );
  if (!parsed.data?.file_key) {
    throw new FeishuApiError(
      `${providerName} file upload response is incomplete`,
      502,
    );
  }
  return parsed.data.file_key;
}

function parseSentMessage(
  body: unknown,
  fallbackError: string,
  providerName: string,
): FeishuSentMessage {
  const parsed = parseFeishuApiResponse(
    feishuMessageResponseSchema,
    body,
    fallbackError,
  );
  if (!parsed.data?.message_id) {
    throw new FeishuApiError(
      `${providerName} message response is incomplete`,
      502,
    );
  }
  return {
    messageId: parsed.data.message_id,
    chatId: parsed.data.chat_id ?? null,
  };
}

export type FeishuMessageDelivery = {
  readonly installationId: string;
  readonly message: FeishuOutboundMessage;
  readonly idempotencyKey?: string;
} & (
  | {
      readonly kind: "send";
      readonly receiveIdType: "chat_id" | "open_id";
      readonly receiveId: string;
    }
  | {
      readonly kind: "reply";
      readonly messageId: string;
      readonly replyInThread?: boolean;
    }
);

export const deliverFeishuMessage$ = command(
  async (
    { set },
    args: FeishuMessageDelivery,
    signal: AbortSignal,
  ): Promise<FeishuSentMessage> => {
    const { token, apiOrigin, providerName } = await set(
      loadFeishuInstallationContext$,
      { installationId: args.installationId },
      signal,
    );
    signal.throwIfAborted();
    const isReply = args.kind === "reply";
    const url = isReply
      ? `${apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(args.messageId)}/reply`
      : `${apiOrigin}/open-apis/im/v1/messages?receive_id_type=${encodeURIComponent(args.receiveIdType)}`;
    const payload = {
      msg_type: args.message.msgType,
      content: JSON.stringify(args.message.content),
      ...(isReply
        ? args.replyInThread
          ? { reply_in_thread: true }
          : {}
        : { receive_id: args.receiveId }),
      ...(args.idempotencyKey ? { uuid: args.idempotencyKey } : {}),
    };
    const response = fetch(url, {
      method: "POST",
      headers: {
        authorization: `Bearer ${token}`,
        "content-type": "application/json; charset=utf-8",
      },
      body: JSON.stringify(payload),
    });
    return parseSentMessage(
      await readJson(response, providerName),
      `${providerName} message ${args.kind} failed`,
      providerName,
    );
  },
);

export function feishuReactionCreationUrl(
  apiOrigin: string,
  messageId: string,
): string {
  return `${apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(messageId)}/reactions`;
}

export function parseFeishuReactionCreationResponse(
  value: unknown,
  providerName: string,
): string {
  const parsed = parseFeishuApiResponse(
    feishuReactionResponseSchema,
    value,
    `${providerName} message reaction failed`,
  );
  if (!parsed.data?.reaction_id) {
    throw new FeishuApiError(
      `${providerName} message reaction response is incomplete`,
      502,
    );
  }
  return parsed.data.reaction_id;
}

export function feishuReactionRemovalUrl(
  apiOrigin: string,
  messageId: string,
  reactionId: string,
): string {
  return `${apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(messageId)}/reactions/${encodeURIComponent(reactionId)}`;
}

export function parseFeishuReactionRemovalResponse(
  value: unknown,
  providerName: string,
): void {
  parseFeishuApiResponse(
    feishuResponseSchema,
    value,
    `${providerName} message reaction removal failed`,
  );
}

export function feishuMessageHistoryUrl(
  apiOrigin: string,
  args: {
    readonly containerType: "chat" | "thread";
    readonly containerId: string;
    readonly pageSize?: number;
  },
): URL {
  const url = new URL(`${apiOrigin}/open-apis/im/v1/messages`);
  url.searchParams.set("container_id_type", args.containerType);
  url.searchParams.set("container_id", args.containerId);
  url.searchParams.set("sort_type", "ByCreateTimeDesc");
  url.searchParams.set("page_size", String(args.pageSize ?? 50));
  url.searchParams.set("with_sender_name", "true");
  // The rendered card representation can replace Markdown and artifact links
  // with image previews. Read the original schema for conversation context.
  url.searchParams.set("card_msg_content_type", "user_card_content");
  return url;
}

export function parseFeishuMessageHistoryResponse(
  value: unknown,
  providerName: string,
): readonly FeishuHistoryMessage[] {
  const parsed = parseFeishuApiResponse(
    feishuMessageHistoryResponseSchema,
    value,
    `${providerName} message history request failed`,
  );
  return parsed.data?.items ?? [];
}

// Documented by Lark's Get chat history endpoint. Provider messages may
// contain request parameters, so only the numeric code crosses this boundary.
const historyRejectionReasons: Readonly<Partial<Record<number, string>>> =
  Object.freeze({
    230_001: "invalid request parameter",
    230_002: "bot outside the chat",
    230_006: "bot capability disabled",
    230_027: "insufficient permissions",
  });
const historyCodeSchema = object({ code: int32() });

export class FeishuHistoryRejection extends Error {
  constructor(
    readonly details: {
      readonly provider: string;
      readonly httpStatus: number;
      readonly providerCode: number | null;
      readonly reason: string;
    },
  ) {
    const { provider, httpStatus, providerCode, reason } = details;
    const code = providerCode === null ? "" : `, code ${providerCode}`;
    super(`${provider} returned HTTP ${httpStatus} (${reason}${code}).`);
  }
}

export async function readFeishuIngressHistory(
  response: Response,
  providerName: string,
  signal: AbortSignal,
): Promise<readonly FeishuHistoryMessage[]> {
  let body: unknown;
  if (response.status === 200) {
    body = safeJsonParse(await response.text());
  } else {
    // The optional diagnostic must not stall the incoming message.
    const readSignal = AbortSignal.any([signal, AbortSignal.timeout(1000)]);
    const read = await settle(
      readBoundedResponseText(response, 16 * 1024, readSignal),
      signal,
    );
    if (read.ok && read.value.kind === "text") {
      body = safeJsonParse(read.value.text);
    }
  }
  const code = historyCodeSchema.safeParse(body).data?.code;
  if (response.status !== 200 || code !== 0) {
    throw new FeishuHistoryRejection({
      provider: providerName,
      httpStatus: response.status,
      providerCode: code || null,
      reason: historyRejectionReasons[code ?? 0] ?? "unknown reason",
    });
  }
  return parseFeishuMessageHistoryResponse(body, providerName);
}
