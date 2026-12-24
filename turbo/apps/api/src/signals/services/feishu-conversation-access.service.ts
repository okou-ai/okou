import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import { feishuRunSource } from "./feishu-run-source.service";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  unknown as zUnknown,
  type infer as zInfer,
  type ZodType,
} from "zod";

import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { db$ } from "../external/db";
import {
  FeishuApiError,
  resolveFeishuInstallationCredentials$,
} from "../external/feishu-client";
import { settle } from "../utils";

function parseAccessData<T>(schema: ZodType<T>, data: unknown): T {
  const parsed = schema.safeParse(data);
  if (!parsed.success) {
    throw new FeishuApiError(
      "The provider returned invalid conversation access information.",
      502,
    );
  }
  return parsed.data;
}

export class FeishuConversationAccessDeniedError extends FeishuApiError {}

function denied(): never {
  throw new FeishuConversationAccessDeniedError(
    "This conversation is unavailable to your connected account and Okou.",
    403,
  );
}

const chatSchema = object({
  chat_mode: zEnum(["group", "topic", "p2p"]),
  owner_id: string().optional(),
  user_manager_id_list: array(string()).optional(),
  moderation_permission: zEnum([
    "all_members",
    "only_owner",
    "moderator_list",
  ]).optional(),
});
const membersSchema = object({
  items: array(
    object({ member_id: string(), member_id_type: literal("open_id") }),
  ),
  has_more: boolean(),
  page_token: string().optional(),
});
const moderationSchema = object({
  moderation_setting: zEnum(["all_members", "only_owner", "moderator_list"]),
  items: array(
    object({ user_id: string(), user_id_type: literal("open_id") }),
  ).optional(),
  has_more: boolean().optional(),
  page_token: string().optional(),
});

async function fetchAccessResponse(
  token: string,
  url: URL,
  signal: AbortSignal,
): Promise<Response> {
  const requested = await settle(
    accept(
      fetch(url, { headers: { authorization: `Bearer ${token}` }, signal }),
      [200],
    ),
    signal,
  );
  if (requested.ok) {
    return requested.value;
  }
  if (
    requested.error instanceof HttpStatusError &&
    requested.error.status >= 300
  ) {
    return requested.error.response;
  }
  throw new FeishuApiError(
    "The provider could not verify conversation access.",
    502,
  );
}

async function readAccessEnvelope(response: Response, signal: AbortSignal) {
  const decoded = await settle(response.json(), signal);
  if (!decoded.ok) {
    throw new FeishuApiError(
      "The provider returned invalid conversation access information.",
      502,
    );
  }
  return parseAccessData(
    object({ code: number(), data: zUnknown().optional() }),
    decoded.value,
  );
}

async function readAccessData(
  args: { token: string; url: URL },
  signal: AbortSignal,
): Promise<unknown> {
  const response = await fetchAccessResponse(args.token, args.url, signal);
  if (response.status >= 500 || response.status === 429) {
    throw new FeishuApiError(
      "The provider is temporarily unable to verify conversation access.",
      502,
    );
  }
  if (!response.ok) {
    throw new FeishuApiError(
      "The provider denied conversation access. Check the bot's chat read permissions.",
      403,
    );
  }
  const body = await readAccessEnvelope(response, signal);
  if (body.code !== 0) {
    throw new FeishuApiError(
      "The provider could not verify conversation access. Check the bot's chat read permissions.",
      403,
    );
  }
  return body.data;
}

// These Get Message outcomes are scoped to the source chat, user or message.
const unavailableMessageCodes = Object.freeze([
  230_002, // The bot is outside the chat.
  230_013, // The bot is unavailable to this user.
  230_050, // The message is invisible to the caller.
  230_110, // The message has been deleted.
]);

/** The preview callback identifies the reader. The original message owns the sender identity. */
export async function readFeishuArtifactMessageSender(
  credentials: { readonly token: string; readonly apiOrigin: string },
  args: {
    readonly messageId: string;
    readonly chatId: string;
    readonly tenantKey: string;
  },
  signal: AbortSignal,
): Promise<string | null> {
  const url = new URL(
    `${credentials.apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(args.messageId)}`,
  );
  url.searchParams.set("user_id_type", "open_id");
  const response = await fetchAccessResponse(credentials.token, url, signal);
  if (
    response.status === 404 ||
    (response.status === 403 &&
      !response.headers.get("content-type")?.includes("application/json"))
  ) {
    return null;
  }
  if (![200, 400, 403].includes(response.status)) {
    throw new FeishuApiError(
      `Message sender lookup returned HTTP ${response.status}.`,
      502,
    );
  }
  const body = await readAccessEnvelope(response, signal);
  if (body.code !== 0 || !response.ok) {
    if (unavailableMessageCodes.includes(body.code)) {
      return null;
    }
    throw new FeishuApiError(
      "The provider could not verify the original message sender.",
      502,
      body.code,
    );
  }
  const messages = parseAccessData(
    object({
      items: array(
        object({
          message_id: string(),
          chat_id: string(),
          deleted: boolean().optional(),
          sender: zUnknown().optional(),
        }),
      ),
    }),
    body.data,
  );
  const message = messages.items.find((item) => {
    return (
      item.message_id === args.messageId &&
      item.chat_id === args.chatId &&
      !item.deleted
    );
  });
  const sender = object({
    sender_type: literal("user"),
    id_type: literal("open_id"),
    id: string().min(1),
    tenant_key: string().optional(),
  }).safeParse(message?.sender);
  return sender.success &&
    (sender.data.tenant_key === undefined ||
      sender.data.tenant_key === args.tenantKey)
    ? sender.data.id
    : null;
}

async function requireFeishuChatMember(
  args: { token: string; base: string; openId: string },
  signal: AbortSignal,
): Promise<void> {
  const { token, base, openId } = args;
  let pageToken: string | undefined;
  const visited = new Set<string>();
  let found = false;
  do {
    const url = new URL(`${base}/members`);
    url.searchParams.set("member_id_type", "open_id");
    url.searchParams.set("page_size", "100");
    if (pageToken) {
      url.searchParams.set("page_token", pageToken);
    }
    const page = parseAccessData(
      membersSchema,
      await readAccessData({ token, url }, signal),
    );
    if (
      page.items.some((member) => {
        return member.member_id === openId;
      })
    ) {
      found = true;
      break;
    }
    if (!page.has_more) {
      break;
    }
    if (!page.page_token || visited.has(page.page_token)) {
      return denied();
    }
    visited.add(page.page_token);
    pageToken = page.page_token;
  } while (pageToken);
  if (!found) {
    return denied();
  }
}

async function requireFeishuChatPosting(
  args: {
    token: string;
    base: string;
    openId: string;
    chat: zInfer<typeof chatSchema>;
  },
  signal: AbortSignal,
): Promise<void> {
  const { token, base, openId, chat } = args;
  if (
    chat.moderation_permission === "all_members" ||
    chat.owner_id === openId ||
    chat.user_manager_id_list?.includes(openId)
  ) {
    return;
  }
  if (chat.moderation_permission === "only_owner") {
    return denied();
  }
  let pageToken: string | undefined;
  const visited = new Set<string>();
  do {
    const url = new URL(`${base}/moderation`);
    url.searchParams.set("user_id_type", "open_id");
    url.searchParams.set("page_size", "100");
    if (pageToken) {
      url.searchParams.set("page_token", pageToken);
    }
    const page = parseAccessData(
      moderationSchema,
      await readAccessData({ token, url }, signal),
    );
    if (page.moderation_setting === "all_members") {
      return;
    }
    if (page.moderation_setting === "only_owner") {
      return denied();
    }
    if (
      page.items?.some((member) => {
        return member.user_id === openId;
      })
    ) {
      return;
    }
    if (!page.has_more) {
      break;
    }
    if (!page.page_token || visited.has(page.page_token)) {
      return denied();
    }
    visited.add(page.page_token);
    pageToken = page.page_token;
  } while (pageToken);
  return denied();
}

async function requireFeishuChatBotMembership(
  args: {
    token: string;
    base: string;
    chat: zInfer<typeof chatSchema>;
  },
  signal: AbortSignal,
): Promise<void> {
  // Reading chat metadata with a tenant token does not prove the bot joined.
  if (args.chat.chat_mode !== "p2p") {
    const present = parseAccessData(
      object({ is_in_chat: boolean() }),
      await readAccessData(
        { token: args.token, url: new URL(`${args.base}/members/is_in_chat`) },
        signal,
      ),
    );
    if (!present.is_in_chat) {
      return denied();
    }
  }
}

interface FeishuConversationAccessArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly installationId: string;
  readonly runId?: string;
  readonly user?: string;
  readonly chat?: string;
  readonly messageId?: string;
  readonly write: boolean;
}

const requireFeishuAccessBinding$ = command(
  async ({ get }, args: FeishuConversationAccessArgs, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({
        connectionId: feishuOrgConnections.id,
        openId: feishuOrgConnections.feishuOpenId,
        installation: feishuOrgInstallations,
      })
      .from(feishuOrgConnections)
      .innerJoin(
        feishuOrgInstallations,
        eq(feishuOrgInstallations.id, feishuOrgConnections.installationId),
      )
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.installationId),
          eq(feishuOrgConnections.userId, args.userId),
          feishuAccountOwnerCondition(args),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return denied();
    }
    const { installation } = row;
    const source =
      installation.orgId === args.orgId
        ? undefined
        : await get(feishuRunSource(args));
    signal.throwIfAborted();
    if (installation.orgId !== args.orgId && !source) {
      return denied();
    }
    return {
      binding: { connectionId: row.connectionId, openId: row.openId },
      installation,
      source,
    };
  },
);

/** Group access and private reads require the caller; outbound DMs may target others. */
export const requireFeishuConversationAccess$ = command(
  async (
    { get, set },
    args: FeishuConversationAccessArgs,
    signal: AbortSignal,
  ): Promise<{ userOpenId?: string; isSelfDm: boolean }> => {
    const { binding, installation, source } = await set(
      requireFeishuAccessBinding$,
      args,
      signal,
    );
    if (args.user) {
      if (!args.write && args.user !== "me" && args.user !== binding.openId) {
        return denied();
      }
      const userOpenId = args.user === "me" ? binding.openId : args.user;
      return { userOpenId, isSelfDm: userOpenId === binding.openId };
    }
    const { token, apiOrigin } = await set(
      resolveFeishuInstallationCredentials$,
      installation,
      signal,
    );
    let chatId = args.chat;
    if (args.messageId) {
      const data = await readAccessData(
        {
          token,
          url: new URL(
            `${apiOrigin}/open-apis/im/v1/messages/${encodeURIComponent(args.messageId)}`,
          ),
        },
        signal,
      );
      const messages = parseAccessData(
        object({
          items: array(object({ message_id: string(), chat_id: string() })),
        }),
        data,
      );
      const message = messages.items.find((item) => {
        return item.message_id === args.messageId;
      });
      if (!message || (chatId && chatId !== message.chat_id)) {
        return denied();
      }
      chatId = message.chat_id;
    }
    if (!chatId || (source && chatId !== source.chatId)) {
      return denied();
    }
    const base = `${apiOrigin}/open-apis/im/v1/chats/${encodeURIComponent(chatId)}`;
    const infoUrl = new URL(base);
    infoUrl.searchParams.set("user_id_type", "open_id");
    const chat = parseAccessData(
      chatSchema,
      await readAccessData({ token, url: infoUrl }, signal),
    );
    await requireFeishuChatBotMembership({ token, base, chat }, signal);
    if (
      args.write &&
      chat.chat_mode === "p2p" &&
      (!source || source.chatType === "p2p")
    ) {
      // A bot can write to another user's private chat. Only a route for
      // this connection identifies the caller as the peer of a p2p chat.
      const [ownChat] = await get(db$)
        .select({ id: feishuChatThreadRoutes.id })
        .from(feishuChatThreadRoutes)
        .where(
          and(
            eq(feishuChatThreadRoutes.connectionId, binding.connectionId),
            eq(feishuChatThreadRoutes.chatId, chatId),
            eq(feishuChatThreadRoutes.userId, args.userId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      return { isSelfDm: Boolean(ownChat) };
    }
    await requireFeishuChatMember(
      { token, base, openId: binding.openId },
      signal,
    );
    if (args.write && chat.chat_mode !== "p2p") {
      await requireFeishuChatPosting(
        { token, base, openId: binding.openId, chat },
        signal,
      );
    }
    return { isSelfDm: chat.chat_mode === "p2p" };
  },
);
