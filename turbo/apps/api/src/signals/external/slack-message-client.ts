import { THREAD_CONTEXT_MESSAGE_LIMIT } from "../../lib/integration-conversation-context";
import { WebClient } from "@slack/web-api";
import { array, object, string } from "zod";

import type { ChatSlackMessageFile } from "@okouai/db/jsonb-contracts/chat-slack-context";
import type {
  SlackAnyBlock,
  SlackKnownBlock,
  SlackView,
} from "./slack-block-kit";
import { optionalEnv } from "../../lib/env";
import { settle } from "../utils";

type OpenDmResult =
  | { readonly kind: "ok"; readonly channelId: string }
  | { readonly kind: "slack_error"; readonly error: string };

interface SlackApiError {
  readonly kind: "slack_error";
  readonly error: string;
  readonly detail?: string;
}

type PostMessageResult =
  | {
      readonly kind: "ok";
      readonly ts: string | undefined;
      readonly channel: string | undefined;
    }
  | SlackApiError;

type GetMessagePermalinkResult =
  | { readonly kind: "ok"; readonly permalink: string }
  | { readonly kind: "slack_error"; readonly error: string };

type PostEphemeralResult =
  | { readonly kind: "ok"; readonly ts: string | undefined }
  | { readonly kind: "slack_error"; readonly error: string };

type GetUploadUrlResult =
  | {
      readonly kind: "ok";
      readonly uploadUrl: string;
      readonly fileId: string;
    }
  | { readonly kind: "slack_error"; readonly error: string };

type CompleteUploadResult =
  | { readonly kind: "ok" }
  | { readonly kind: "slack_error"; readonly error: string };

type GetFileInfoResult =
  | { readonly kind: "ok"; readonly file: SlackFileInfo | undefined }
  | { readonly kind: "slack_error"; readonly error: string };

export interface SlackFileInfo {
  readonly id?: string;
  readonly name?: string;
  readonly title?: string;
  readonly mimetype?: string;
  readonly filetype?: string;
  readonly size?: number;
  readonly permalink?: string;
  readonly channels?: readonly string[];
  readonly groups?: readonly string[];
  readonly ims?: readonly string[];
  readonly url_private_download?: string;
}

export interface SlackUserInfo {
  readonly id: string;
  readonly teamId?: string;
  readonly deleted?: boolean;
  readonly isBot?: boolean;
  readonly name?: string;
  readonly email?: string;
  readonly timezone?: string;
}

export interface SlackUserInfoResolver {
  readonly resolveMany: (
    userIds: readonly string[],
  ) => Promise<Map<string, SlackUserInfo>>;
}

export interface SlackRichTextStyle {
  readonly bold?: boolean;
  readonly italic?: boolean;
  readonly strike?: boolean;
  readonly code?: boolean;
}

export interface SlackRichTextElement {
  readonly type: string;
  readonly text?: string;
  readonly url?: string;
  readonly name?: string;
  readonly unicode?: string;
  readonly user_id?: string;
  readonly usergroup_id?: string;
  readonly channel_id?: string;
  readonly range?: string;
  readonly style?: SlackRichTextStyle | string;
  readonly indent?: number;
  readonly offset?: number;
  readonly language?: string;
  readonly elements?: readonly SlackRichTextElement[];
}

export interface SlackMessageBlock {
  readonly type: string;
  readonly elements?: readonly SlackRichTextElement[];
}

export interface SlackMessageAttachment {
  readonly image_url?: string;
  readonly image_width?: number;
  readonly image_height?: number;
  readonly thumb_url?: string;
  readonly title?: string;
  readonly fallback?: string;
}

export interface SlackConversationMessage {
  readonly user?: string;
  readonly text?: string;
  readonly ts?: string;
  readonly bot_id?: string;
  readonly files?: readonly ChatSlackMessageFile[];
  readonly attachments?: readonly SlackMessageAttachment[];
  readonly blocks?: readonly SlackMessageBlock[];
}

/**
 * The Slack operations this API performs, exposed as a handle so no caller
 * outside this module names an SDK type. See `tsconfig.gateways.json`.
 */
export interface SlackClient {
  readonly fetchConversationMembers: (
    channel: string,
  ) => Promise<readonly string[]>;
  readonly openDMChannel: (userId: string) => Promise<OpenDmResult>;
  readonly postMessage: (
    channel: string,
    text: string,
    options?: {
      readonly threadTs?: string;
      readonly blocks?: SlackAnyBlock[];
    },
  ) => Promise<PostMessageResult>;
  readonly getMessagePermalink: (
    channel: string,
    messageTs: string,
  ) => Promise<GetMessagePermalinkResult>;
  readonly setThreadStatus: (
    channel: string,
    threadTs: string,
    status: string,
  ) => Promise<void>;
  readonly publishAppHome: (userId: string, view: SlackView) => Promise<void>;
  readonly openView: (
    triggerId: string,
    view: SlackView,
  ) => Promise<{ readonly viewId: string | undefined }>;
  readonly updateView: (viewId: string, view: SlackView) => Promise<void>;
  readonly postEphemeral: (options: {
    readonly channel: string;
    readonly user: string;
    readonly text: string;
    readonly threadTs?: string;
    readonly blocks?: SlackAnyBlock[];
  }) => Promise<PostEphemeralResult>;
  readonly getUploadUrlExternal: (args: {
    readonly filename: string;
    readonly length: number;
  }) => Promise<GetUploadUrlResult>;
  readonly completeUploadExternal: (args: {
    readonly fileId: string;
    readonly channel: string;
    readonly threadTs?: string;
    readonly title?: string;
    readonly initialComment?: string;
  }) => Promise<CompleteUploadResult>;
  readonly getFileInfo: (fileId: string) => Promise<GetFileInfoResult>;
  readonly createUserInfoResolver: () => SlackUserInfoResolver;
  readonly fetchUserIdentity: (
    userId: string,
  ) => Promise<SlackUserInfo | undefined>;
  readonly fetchUserInfoMap: (
    userIds: readonly string[],
    resolver?: SlackUserInfoResolver,
  ) => Promise<Map<string, SlackUserInfo>>;
  readonly fetchThreadMessages: (
    channel: string,
    threadTs: string,
  ) => Promise<readonly SlackConversationMessage[]>;
  readonly fetchChannelMessages: (
    channel: string,
    limit: number,
    latest?: string,
  ) => Promise<readonly SlackConversationMessage[]>;
}

function resolveSlackApiUrl(): string | undefined {
  return optionalEnv("SLACK_API_URL");
}

function buildWebClient(token: string, automaticRetries = true): WebClient {
  const slackApiUrl = resolveSlackApiUrl();
  if (!slackApiUrl) {
    return new WebClient(
      token,
      automaticRetries
        ? undefined
        : { retryConfig: { retries: 0 }, rejectRateLimitedCalls: true },
    );
  }

  return new WebClient(token, {
    slackApiUrl,
    retryConfig: { retries: automaticRetries ? 1 : 0 },
    rejectRateLimitedCalls: !automaticRetries,
  });
}

export interface SlackLinkUnfurl {
  readonly blocks: SlackKnownBlock[];
}

/** Publish optional previews independently of the chat client. */
export async function unfurlSlackLinks(
  token: string,
  args: {
    readonly channel: string;
    readonly ts: string;
    readonly unfurls: Record<string, SlackLinkUnfurl>;
  },
  signal: AbortSignal,
): Promise<void> {
  signal.throwIfAborted();
  const web = new WebClient(token, {
    slackApiUrl: resolveSlackApiUrl(),
    retryConfig: { retries: 2, minTimeout: 1000, maxTimeout: 2000 },
    rejectRateLimitedCalls: true,
  });
  await web.chat.unfurl(args);
  signal.throwIfAborted();
}

/** Replace only the ephemeral message associated with a verified interaction. */
export async function replaceSlackEphemeral(
  responseUrl: string,
  text: string,
  signal: AbortSignal,
): Promise<void> {
  const url = new URL(responseUrl);
  if (
    url.protocol !== "https:" ||
    !["hooks.slack.com", "hooks.slack-gov.com"].includes(url.hostname) ||
    url.port ||
    url.username ||
    url.password ||
    !url.pathname.startsWith("/actions/")
  ) {
    throw new Error("Invalid Slack interaction response URL");
  }
  const response = await fetch(url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({
      response_type: "ephemeral",
      replace_original: true,
      text,
      blocks: [],
    }),
    signal,
  });
  if (!response.ok) {
    throw new Error(`Slack interaction update failed (${response.status})`);
  }
}

function isSlackPlatformError(
  err: unknown,
): err is Error & { data: { error: string } } {
  if (!(err instanceof Error) || !("data" in err)) {
    return false;
  }
  const { data } = err as { data: unknown };
  return (
    typeof data === "object" &&
    data !== null &&
    "error" in data &&
    typeof (data as { error: unknown }).error === "string"
  );
}

const SLACK_REQUEST_ERROR = "slack_webapi_request_error";
const SLACK_HTTP_ERROR = "slack_webapi_http_error";
const SLACK_RATE_LIMITED_ERROR = "slack_webapi_rate_limited_error";

function isRetryableSlackPlatformError(code: string): boolean {
  return (
    code === "internal_error" ||
    code === "ratelimited" ||
    code === "request_timeout" ||
    code === "service_unavailable"
  );
}

function isOptionalContextAuthorizationError(code: string): boolean {
  return (
    code === "channel_not_found" ||
    code === "missing_scope" ||
    code === "no_permission" ||
    code === "not_in_channel"
  );
}

class SlackMessageClientError extends Error {
  readonly code: string;
  readonly retryable: boolean;
  readonly retryAfterMs: number | null;

  constructor(
    error: unknown,
    args: {
      readonly code: string;
      readonly retryable: boolean;
      readonly retryAfterMs?: number;
    },
  ) {
    super(error instanceof Error ? error.message : "Slack request failed", {
      cause: error,
    });
    this.name = "SlackMessageClientError";
    this.code = args.code;
    this.retryable = args.retryable;
    this.retryAfterMs = args.retryAfterMs ?? null;
  }
}

interface SlackMessageClientFailure {
  readonly code: string;
  readonly retryable: boolean;
  readonly retryAfterMs: number | null;
}

export function slackMessageClientFailure(
  error: unknown,
): SlackMessageClientFailure | null {
  if (!(error instanceof SlackMessageClientError)) {
    return null;
  }
  return {
    code: error.code,
    retryable: error.retryable,
    retryAfterMs: error.retryAfterMs,
  };
}

export function isOptionalSlackConversationContextFailure(
  error: unknown,
): boolean {
  const failure = slackMessageClientFailure(error);
  return Boolean(failure && isOptionalContextAuthorizationError(failure.code));
}

function slackMessageClientError(error: unknown): SlackMessageClientError {
  if (error instanceof SlackMessageClientError) {
    return error;
  }
  if (isSlackPlatformError(error)) {
    return new SlackMessageClientError(error, {
      code: error.data.error,
      retryable: isRetryableSlackPlatformError(error.data.error),
    });
  }
  if (error instanceof Error && "code" in error) {
    const code = (error as { readonly code: unknown }).code;
    if (code === SLACK_RATE_LIMITED_ERROR) {
      const retryAfter =
        "retryAfter" in error && typeof error.retryAfter === "number"
          ? error.retryAfter
          : 0;
      return new SlackMessageClientError(error, {
        code,
        retryable: true,
        retryAfterMs: Math.max(0, retryAfter * 1000),
      });
    }
    if (code === SLACK_REQUEST_ERROR) {
      return new SlackMessageClientError(error, { code, retryable: true });
    }
    if (code === SLACK_HTTP_ERROR) {
      const statusCode =
        "statusCode" in error && typeof error.statusCode === "number"
          ? error.statusCode
          : 0;
      return new SlackMessageClientError(error, {
        code: `${code}:${statusCode || "unknown"}`,
        retryable: statusCode >= 500,
      });
    }
  }
  return new SlackMessageClientError(error, {
    code: "unknown_slack_error",
    retryable: false,
  });
}

async function readSlackConversation<T>(
  operation: () => Promise<T>,
): Promise<T> {
  const result = await settle(operation());
  if (!result.ok) {
    throw slackMessageClientError(result.error);
  }
  return result.value;
}

function hasSlackUserIdentity(
  user: { id?: string; team_id?: string },
  userId: string,
): boolean {
  return user.id === userId && Boolean(user.team_id);
}

function isSlackUserUnavailable(error: unknown): boolean {
  return ["user_not_found", "user_not_visible"].includes(
    slackMessageClientFailure(error)?.code ?? "",
  );
}

async function fetchSlackUserInfo(
  client: WebClient,
  userId: string,
  requireIdentity = false,
): Promise<SlackUserInfo | undefined> {
  const lookup = await settle(client.users.info({ user: userId }));
  if (!lookup.ok) {
    if (isSlackUserUnavailable(lookup.error)) {
      return undefined;
    }
    throw lookup.error;
  }
  const result = lookup.value;
  if (!result.ok || !result.user) {
    return undefined;
  }

  const user = result.user;
  if (requireIdentity && !hasSlackUserIdentity(user, userId)) {
    return undefined;
  }
  const name =
    user.profile?.display_name ||
    user.profile?.real_name ||
    user.real_name ||
    user.name;
  const email = user.profile?.email;
  const timezone = user.tz_label || user.tz;

  return {
    id: userId,
    teamId: user.team_id,
    deleted: user.deleted,
    isBot: user.is_bot,
    name: name || undefined,
    email: email || undefined,
    timezone: timezone || undefined,
  };
}

function buildUserInfoResolver(client: WebClient): SlackUserInfoResolver {
  const cache = new Map<string, SlackUserInfo>();
  const inFlight = new Map<string, Promise<SlackUserInfo | undefined>>();

  const startLookup = (userId: string): Promise<SlackUserInfo | undefined> => {
    const promise = (async () => {
      const info = await fetchSlackUserInfo(client, userId);
      if (info) {
        cache.set(userId, info);
      }
      return info;
    })().finally(() => {
      inFlight.delete(userId);
    });
    inFlight.set(userId, promise);
    return promise;
  };

  const resolveOne = async (
    userId: string,
  ): Promise<SlackUserInfo | undefined> => {
    const cached = cache.get(userId);
    if (cached) {
      return cached;
    }

    const active = inFlight.get(userId);
    if (active) {
      return await active;
    }

    return await startLookup(userId);
  };

  return {
    async resolveMany(userIds) {
      const map = new Map<string, SlackUserInfo>();
      const uniqueIds = [...new Set(userIds)];
      const results = await Promise.allSettled(
        uniqueIds.map(async (id) => {
          const info = await resolveOne(id);
          return { id, info };
        }),
      );

      for (const result of results) {
        if (result.status === "fulfilled" && result.value.info) {
          map.set(result.value.id, result.value.info);
        }
      }

      return map;
    },
  };
}

// Provider messages may echo user content. Only surface a numeric limit and
// a known Block Kit field path, never the original diagnostic.
function blockLengthDetail(data: unknown): string | undefined {
  const parsed = object({
    response_metadata: object({ messages: array(string()) }),
  }).safeParse(data);
  if (!parsed.success) {
    return undefined;
  }
  for (const message of parsed.data.response_metadata.messages) {
    const match =
      /^\[ERROR\] must be less than (\d{1,6}) characters \[json-pointer:(\/blocks\/\d{1,2}(?:\/(?:text|fields|elements|accessory|\d{1,2})){1,6})\]$/u.exec(
        message,
      );
    if (match) {
      return `${match[2]} must be less than ${match[1]} characters`;
    }
  }
  return undefined;
}

async function callSlackApi<T>(
  request: Promise<T>,
  fallbackError?: string,
): Promise<{ readonly kind: "ok"; readonly value: T } | SlackApiError> {
  const result = await settle(request);
  if (!result.ok) {
    if (isSlackPlatformError(result.error)) {
      const { data } = result.error;
      return {
        kind: "slack_error",
        error: data.error,
        detail:
          data.error === "invalid_blocks" ? blockLengthDetail(data) : undefined,
      };
    }
    if (fallbackError !== undefined) {
      return { kind: "slack_error", error: fallbackError };
    }
    throw result.error;
  }
  return { kind: "ok", value: result.value };
}

async function fetchSlackConversationMembers(
  web: WebClient,
  channel: string,
): Promise<readonly string[]> {
  const members = new Set<string>();
  const cursors = new Set<string>();
  let cursor: string | undefined;
  do {
    const page = await web.conversations.members({
      channel,
      cursor,
      limit: 200,
    });
    if (!page.ok || !page.members) {
      throw new Error("Slack channel membership is unavailable");
    }
    for (const member of page.members) {
      members.add(member);
    }
    cursor = page.response_metadata?.next_cursor || undefined;
    if (cursor && cursors.has(cursor)) {
      throw new Error("Slack returned an incomplete channel member list");
    }
    if (cursor) {
      cursors.add(cursor);
    }
  } while (cursor);
  return [...members];
}

async function fetchSlackUserInfoMap(
  web: WebClient,
  userIds: readonly string[],
  resolver?: SlackUserInfoResolver,
): Promise<Map<string, SlackUserInfo>> {
  if (resolver) {
    return await resolver.resolveMany(userIds);
  }
  const map = new Map<string, SlackUserInfo>();
  await Promise.allSettled(
    [...new Set(userIds)].map(async (id) => {
      const info = await fetchSlackUserInfo(web, id);
      if (info) {
        map.set(id, info);
      }
    }),
  );
  return map;
}

function createSlackUploadMethods(
  web: WebClient,
): Pick<
  SlackClient,
  "getUploadUrlExternal" | "completeUploadExternal" | "getFileInfo"
> {
  return {
    async getUploadUrlExternal(args) {
      const result = await callSlackApi(
        web.files.getUploadURLExternal({
          filename: args.filename,
          length: args.length,
        }),
      );
      if (result.kind !== "ok") {
        return result;
      }
      if (
        !result.value.ok ||
        !result.value.upload_url ||
        !result.value.file_id
      ) {
        return {
          kind: "slack_error",
          error: result.value.error ?? "unknown error",
        };
      }
      return {
        kind: "ok",
        uploadUrl: result.value.upload_url,
        fileId: result.value.file_id,
      };
    },
    async completeUploadExternal(args) {
      const result = await callSlackApi(
        web.files.completeUploadExternal({
          files: [{ id: args.fileId, title: args.title }],
          channel_id: args.channel,
          thread_ts: args.threadTs,
          initial_comment: args.initialComment,
        }),
      );
      return result.kind === "ok" ? { kind: "ok" } : result;
    },
    async getFileInfo(fileId) {
      const result = await callSlackApi(web.files.info({ file: fileId }));
      return result.kind === "ok"
        ? { kind: "ok", file: result.value.file as SlackFileInfo | undefined }
        : result;
    },
  };
}

export function createSlackClient(
  token: string,
  options?: { automaticRetries: boolean },
): SlackClient {
  const web = buildWebClient(token, options?.automaticRetries);

  return {
    fetchConversationMembers: (channel) => {
      return fetchSlackConversationMembers(web, channel);
    },
    async openDMChannel(userId) {
      const result = await callSlackApi(
        web.conversations.open({ users: userId }),
        "open_dm_failed",
      );
      if (result.kind !== "ok") {
        return result;
      }
      return result.value.channel?.id
        ? { kind: "ok", channelId: result.value.channel.id }
        : { kind: "slack_error", error: "missing_channel_id" };
    },
    async postMessage(channel, text, postOptions) {
      const result = await callSlackApi(
        web.chat.postMessage({
          channel,
          text,
          thread_ts: postOptions?.threadTs,
          blocks: postOptions?.blocks,
        }),
      );
      return result.kind === "ok"
        ? { kind: "ok", ts: result.value.ts, channel: result.value.channel }
        : result;
    },
    async getMessagePermalink(channel, messageTs) {
      const result = await callSlackApi(
        web.chat.getPermalink({ channel, message_ts: messageTs }),
        "get_permalink_failed",
      );
      if (result.kind !== "ok") {
        return result;
      }
      return result.value.permalink
        ? { kind: "ok", permalink: result.value.permalink }
        : { kind: "slack_error", error: "missing_permalink" };
    },
    async setThreadStatus(channel, threadTs, status) {
      await web.apiCall("agents.sessions.setStatus", {
        channel_id: channel,
        thread_ts: threadTs,
        status: status ? "processing" : "active",
      });
    },
    async publishAppHome(userId, view) {
      await web.views.publish({ user_id: userId, view });
    },
    async openView(triggerId, view) {
      const result = await web.views.open({ trigger_id: triggerId, view });
      return { viewId: result.view?.id };
    },
    async updateView(viewId, view) {
      await web.views.update({ view_id: viewId, view });
    },
    async postEphemeral(postOptions) {
      const result = await callSlackApi(
        web.chat.postEphemeral({
          channel: postOptions.channel,
          user: postOptions.user,
          text: postOptions.text,
          thread_ts: postOptions.threadTs,
          blocks: postOptions.blocks,
        }),
        "post_ephemeral_failed",
      );
      return result.kind === "ok"
        ? { kind: "ok", ts: result.value.message_ts }
        : result;
    },
    ...createSlackUploadMethods(web),
    createUserInfoResolver: () => {
      return buildUserInfoResolver(web);
    },
    fetchUserIdentity: (userId) => {
      return fetchSlackUserInfo(web, userId, true);
    },
    fetchUserInfoMap: (userIds, resolver) => {
      return fetchSlackUserInfoMap(web, userIds, resolver);
    },
    async fetchThreadMessages(channel, threadTs) {
      const result = await readSlackConversation(() => {
        return web.conversations.replies({
          channel,
          ts: threadTs,
          limit: THREAD_CONTEXT_MESSAGE_LIMIT,
        });
      });
      return (result.messages ?? []) as SlackConversationMessage[];
    },
    async fetchChannelMessages(channel, limit, latest) {
      const result = await readSlackConversation(() => {
        return web.conversations.history({
          channel,
          limit,
          ...(latest && { latest }),
        });
      });
      return [
        ...((result.messages ?? []) as SlackConversationMessage[]),
      ].reverse();
    },
  };
}
